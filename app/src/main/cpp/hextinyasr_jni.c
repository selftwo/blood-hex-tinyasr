#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <limits.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#include "tinyasr/include/tinyasr.h"
#include "tinyasr/include/tinylid.h"
#include "hexblood.h"

#define LOG_TAG "BloodHexASR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define BLOOD_STACK_BUF_SIZE 4096
#define PCM_STACK_SAMPLES 4096

/* Cached JNI global references initialized once in JNI_OnLoad to avoid repeated FindClass/GetMethodID overhead. */
static jclass g_string_cls = NULL;
static jmethodID g_string_ctor_utf8 = NULL;
static jmethodID g_string_get_bytes = NULL;
static jstring g_utf8_name = NULL;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) {
        return JNI_VERSION_1_6;
    }
    jclass localStrCls = (*env)->FindClass(env, "java/lang/String");
    if (localStrCls != NULL && !(*env)->ExceptionCheck(env)) {
        g_string_cls = (jclass)(*env)->NewGlobalRef(env, localStrCls);
        g_string_ctor_utf8 = (*env)->GetMethodID(env, g_string_cls, "<init>", "([BLjava/lang/String;)V");
        g_string_get_bytes = (*env)->GetMethodID(env, g_string_cls, "getBytes", "(Ljava/lang/String;)[B");
        (*env)->DeleteLocalRef(env, localStrCls);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            g_string_ctor_utf8 = NULL;
            g_string_get_bytes = NULL;
        }
    }
    jstring localUtf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (localUtf8 != NULL && !(*env)->ExceptionCheck(env)) {
        g_utf8_name = (jstring)(*env)->NewGlobalRef(env, localUtf8);
        (*env)->DeleteLocalRef(env, localUtf8);
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) return;
    if (g_utf8_name != NULL) { (*env)->DeleteGlobalRef(env, g_utf8_name); g_utf8_name = NULL; }
    if (g_string_cls != NULL) { (*env)->DeleteGlobalRef(env, g_string_cls); g_string_cls = NULL; }
    g_string_ctor_utf8 = NULL;
    g_string_get_bytes = NULL;
}

static double monotonic_seconds(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static _Thread_local int tls_pinned_cores = -1;

/* Pins the calling engine thread to the fastest CPU cluster (cached per thread so /sys is read once).
 * On Snapdragon 8 Gen 2 (S23 Ultra: 1x X3 @ 1024 + 4x A715/A710 @ ~760 + 3x A510 @ ~350),
 * selecting performance+prime cores (up to 4) keeps TinyASR off efficiency cores. */
static int pin_to_big_cores(void) {
    if (tls_pinned_cores >= 0) return tls_pinned_cores;

    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[80];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max_cap) max_cap = cap[n];
    }
    if (n <= 0 || max_cap <= 0) {
        tls_pinned_cores = 0;
        return 0;
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    int big = 0;
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big < 2) {
        CPU_ZERO(&set);
        big = 0;
        for (int i = 0; i < n; i++) {
            if (cap[i] * 10 >= max_cap * 6) {
                CPU_SET(i, &set);
                big++;
            }
        }
    }
    if (big > 0 && big < n) {
        if (sched_setaffinity(0, sizeof(set), &set) != 0) {
            tls_pinned_cores = 0;
            return 0;
        }
    }
    if (big > 4) big = 4;
    tls_pinned_cores = big;
    return big;
}

static uint8_t *read_entire_file(const char *path, size_t *out_len) {
    if (path == NULL || out_len == NULL) return NULL;
    FILE *f = fopen(path, "rb");
    if (f == NULL) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
    long sz = ftell(f);
    if (sz <= 0) { fclose(f); return NULL; }
    rewind(f);
    uint8_t *buf = (uint8_t *)malloc((size_t)sz);
    if (buf == NULL) { fclose(f); return NULL; }
    size_t got = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    if (got != (size_t)sz) {
        free(buf);
        return NULL;
    }
    *out_len = got;
    return buf;
}

static jbyteArray bytes_to_jbytearray(JNIEnv *env, const uint8_t *data, size_t len) {
    if (len > (size_t)INT_MAX) return NULL;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr == NULL || (*env)->ExceptionCheck(env)) return NULL;
    if (len > 0 && data != NULL) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->DeleteLocalRef(env, arr);
            return NULL;
        }
    }
    return arr;
}

static jstring bytes_to_jstring_utf8(JNIEnv *env, const uint8_t *data, size_t len) {
    jbyteArray bytes = bytes_to_jbytearray(env, data, len);
    if (bytes == NULL) return NULL;

    if (g_string_cls != NULL && g_string_ctor_utf8 != NULL && g_utf8_name != NULL) {
        jstring result = (jstring)(*env)->NewObject(env, g_string_cls, g_string_ctor_utf8, bytes, g_utf8_name);
        (*env)->DeleteLocalRef(env, bytes);
        if ((*env)->ExceptionCheck(env)) return NULL;
        return result;
    }

    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    if (strCls == NULL || (*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, bytes);
        return NULL;
    }
    jmethodID ctor = (*env)->GetMethodID(env, strCls, "<init>", "([BLjava/lang/String;)V");
    if (ctor == NULL || (*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, strCls);
        (*env)->DeleteLocalRef(env, bytes);
        return NULL;
    }
    jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
    if (utf8 == NULL || (*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, strCls);
        (*env)->DeleteLocalRef(env, bytes);
        return NULL;
    }
    jstring result = (jstring)(*env)->NewObject(env, strCls, ctor, bytes, utf8);
    (*env)->DeleteLocalRef(env, bytes);
    (*env)->DeleteLocalRef(env, utf8);
    (*env)->DeleteLocalRef(env, strCls);
    if ((*env)->ExceptionCheck(env)) return NULL;
    return result;
}

static jstring cstr_to_jstring_utf8(JNIEnv *env, const char *s) {
    if (s == NULL) return NULL;
    return bytes_to_jstring_utf8(env, (const uint8_t *)s, strlen(s));
}

/* Vectorized ARM64 NEON PCM16 -> float32 conversion (8 samples/iter), scalar fallback elsewhere. */
static inline void pcm16_to_f32_into(const jshort *src, float *dst, jint length) {
    const float inv = 1.0f / 32768.0f;
    jint i = 0;
#if defined(__aarch64__)
    const float32x4_t vinv = vdupq_n_f32(inv);
    for (; i + 8 <= length; i += 8) {
        int16x8_t s = vld1q_s16((const int16_t *)(src + i));
        int32x4_t lo32 = vmovl_s16(vget_low_s16(s));
        int32x4_t hi32 = vmovl_high_s16(s);
        float32x4_t lof = vmulq_f32(vcvtq_f32_s32(lo32), vinv);
        float32x4_t hif = vmulq_f32(vcvtq_f32_s32(hi32), vinv);
        vst1q_f32(dst + i, lof);
        vst1q_f32(dst + i + 4, hif);
    }
#endif
    for (; i < length; i++) {
        dst[i] = (float)src[i] * inv;
    }
}

/* Validates [offset, offset+length), reads jshortArray into stack buffer when length <= PCM_STACK_SAMPLES
 * (zero malloc/free per 200ms chunk!), and converts to float32 [-1, 1]. Returns 1 on success. */
static int convert_pcm16_to_f32_buf(
    JNIEnv *env, jshortArray jPcm, jint offset, jint length,
    float *stack_fbuf, jshort *stack_sbuf,
    float **out_fbuf, int *out_heap_alloc) {
    *out_fbuf = NULL;
    *out_heap_alloc = 0;
    if (jPcm == NULL || offset < 0 || length <= 0) return 0;
    jsize arrLen = (*env)->GetArrayLength(env, jPcm);
    if (offset > arrLen || length > arrLen - offset) {
        LOGE("PCM16 bounds violation: offset=%d len=%d arrLen=%d", offset, length, (int)arrLen);
        return 0;
    }
    if (length <= PCM_STACK_SAMPLES) {
        (*env)->GetShortArrayRegion(env, jPcm, offset, length, stack_sbuf);
        if ((*env)->ExceptionCheck(env)) return 0;
        pcm16_to_f32_into(stack_sbuf, stack_fbuf, length);
        *out_fbuf = stack_fbuf;
        return 1;
    }
    jshort *sbuf = (jshort *)malloc((size_t)length * sizeof(jshort));
    float *fbuf = (float *)malloc((size_t)length * sizeof(float));
    if (sbuf == NULL || fbuf == NULL) {
        free(sbuf);
        free(fbuf);
        return 0;
    }
    (*env)->GetShortArrayRegion(env, jPcm, offset, length, sbuf);
    if ((*env)->ExceptionCheck(env)) {
        free(sbuf);
        free(fbuf);
        return 0;
    }
    pcm16_to_f32_into(sbuf, fbuf, length);
    free(sbuf);
    *out_fbuf = fbuf;
    *out_heap_alloc = 1;
    return 1;
}

/* Standard UTF-8 extraction with cached JNI globals, NULL checks, and pending-exception hygiene. */
static int get_utf8_bytes(JNIEnv *env, jstring s, jbyteArray *out_arr, const uint8_t **out_ptr, size_t *out_len) {
    *out_arr = NULL;
    *out_ptr = NULL;
    *out_len = 0;
    if (s == NULL) return 1;
    if ((*env)->ExceptionCheck(env)) return 0;

    jbyteArray arr = NULL;
    if (g_string_get_bytes != NULL && g_utf8_name != NULL) {
        arr = (jbyteArray)(*env)->CallObjectMethod(env, s, g_string_get_bytes, g_utf8_name);
    } else {
        jclass strCls = (*env)->FindClass(env, "java/lang/String");
        if (strCls == NULL || (*env)->ExceptionCheck(env)) return 0;
        jmethodID getBytes = (*env)->GetMethodID(env, strCls, "getBytes", "(Ljava/lang/String;)[B");
        if (getBytes == NULL || (*env)->ExceptionCheck(env)) {
            (*env)->DeleteLocalRef(env, strCls);
            return 0;
        }
        jstring utf8 = (*env)->NewStringUTF(env, "UTF-8");
        if (utf8 == NULL || (*env)->ExceptionCheck(env)) {
            (*env)->DeleteLocalRef(env, strCls);
            return 0;
        }
        arr = (jbyteArray)(*env)->CallObjectMethod(env, s, getBytes, utf8);
        (*env)->DeleteLocalRef(env, utf8);
        (*env)->DeleteLocalRef(env, strCls);
    }
    if (arr == NULL || (*env)->ExceptionCheck(env)) return 0;

    jsize n = (*env)->GetArrayLength(env, arr);
    if (n == 0) {
        (*env)->DeleteLocalRef(env, arr);
        return 1;
    }
    jbyte *p = (*env)->GetByteArrayElements(env, arr, NULL);
    if (p == NULL || (*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, arr);
        return 0;
    }
    *out_arr = arr;
    *out_ptr = (const uint8_t *)p;
    *out_len = (size_t)n;
    return 1;
}

static void release_utf8_bytes(JNIEnv *env, jbyteArray arr, const uint8_t *ptr) {
    if (arr != NULL) {
        if (ptr != NULL) {
            (*env)->ReleaseByteArrayElements(env, arr, (jbyte *)ptr, JNI_ABORT);
        }
        (*env)->DeleteLocalRef(env, arr);
    }
}

/* Copies a jstring to a NUL-terminated standard UTF-8 C string (handles 4-byte emojis cleanly). */
static char *copy_utf8_cstr(JNIEnv *env, jstring s) {
    if (s == NULL) return NULL;
    jbyteArray arr = NULL;
    const uint8_t *ptr = NULL;
    size_t len = 0;
    if (!get_utf8_bytes(env, s, &arr, &ptr, &len)) return NULL;
    char *copy = (char *)malloc(len + 1);
    if (copy != NULL) {
        if (len > 0 && ptr != NULL) memcpy(copy, ptr, len);
        copy[len] = '\0';
    }
    release_utf8_bytes(env, arr, ptr);
    return copy;
}

/* =========================== TinyASR Native JNI =========================== */

JNIEXPORT jint JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativePinBigCores(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jint)pin_to_big_cores();
}

JNIEXPORT jlong JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeLoadModels(
    JNIEnv *env, jclass clazz,
    jstring jAsrPath, jstring jVadPath, jstring jParaPath, jint threads) {
    (void)clazz;
    if (jAsrPath == NULL || jVadPath == NULL) return 0;
    pin_to_big_cores();
    char *asrPath = copy_utf8_cstr(env, jAsrPath);
    char *vadPath = copy_utf8_cstr(env, jVadPath);
    char *paraPath = copy_utf8_cstr(env, jParaPath);
    if (asrPath == NULL || vadPath == NULL) {
        free(paraPath); free(vadPath); free(asrPath);
        return 0;
    }

    char err[512] = {0};
    tinyasr_models *m = tinyasr_load_file(asrPath, vadPath, err, sizeof(err));
    if (m == NULL) {
        LOGE("tinyasr_load_file failed for %s: %s", asrPath, err);
    } else {
        if (paraPath != NULL && paraPath[0] != '\0') {
            char perr[512] = {0};
            if (!tinyasr_set_para_file(m, paraPath, perr, sizeof(perr))) {
                LOGW("tinyasr_set_para_file failed: %s", perr);
            }
        }
        int nthreads = (threads > 0 && threads <= 4) ? threads : 2;
        tinyasr_set_threads(m, (uint32_t)nthreads);
        LOGI("Loaded TinyASR pack %s with %d threads", asrPath, nthreads);
    }

    free(paraPath);
    free(vadPath);
    free(asrPath);
    return (jlong)(uintptr_t)m;
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFreeModels(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    if (handle != 0) {
        tinyasr_free((tinyasr_models *)(uintptr_t)handle);
    }
}

JNIEXPORT jobjectArray JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeModelLanguages(JNIEnv *env, jclass clazz, jlong handle) {
    (void)clazz;
    if (handle == 0) return NULL;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    uint32_t count = tinyasr_lang_count(m);
    jclass strCls = (*env)->FindClass(env, "java/lang/String");
    if (strCls == NULL || (*env)->ExceptionCheck(env)) return NULL;
    jobjectArray arr = (*env)->NewObjectArray(env, (jsize)count, strCls, NULL);
    if (arr == NULL || (*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, strCls);
        return NULL;
    }
    for (uint32_t i = 0; i < count; i++) {
        const char *code = tinyasr_lang(m, i);
        if (code != NULL) {
            jstring s = cstr_to_jstring_utf8(env, code);
            if (s == NULL || (*env)->ExceptionCheck(env)) {
                (*env)->DeleteLocalRef(env, arr);
                (*env)->DeleteLocalRef(env, strCls);
                return NULL;
            }
            (*env)->SetObjectArrayElement(env, arr, (jsize)i, s);
            (*env)->DeleteLocalRef(env, s);
        }
    }
    (*env)->DeleteLocalRef(env, strCls);
    return arr;
}

JNIEXPORT jlong JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeSessionNew(
    JNIEnv *env, jclass clazz, jlong modelsHandle, jstring jLang, jint beam, jboolean lowCpu) {
    (void)clazz;
    if (modelsHandle == 0 || jLang == NULL) return 0;
    pin_to_big_cores();
    char *lang = copy_utf8_cstr(env, jLang);
    if (lang == NULL) return 0;
    char err[512] = {0};
    tinyasr_session *s = tinyasr_session_new(
        (const tinyasr_models *)(uintptr_t)modelsHandle,
        lang,
        monotonic_seconds,
        (uint32_t)(beam >= 0 ? beam : 0),
        lowCpu ? 1 : 0,
        err,
        sizeof(err)
    );
    if (s == NULL) {
        LOGE("tinyasr_session_new(%s) failed: %s", lang, err);
    }
    free(lang);
    return (jlong)(uintptr_t)s;
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeSessionSetContext(
    JNIEnv *env, jclass clazz, jlong sessionHandle,
    jstring jTitle, jstring jDesc, jstring jCaption, jfloat score) {
    (void)clazz;
    if (sessionHandle == 0) return;
    char *title = copy_utf8_cstr(env, jTitle);
    char *desc = copy_utf8_cstr(env, jDesc);
    char *caption = copy_utf8_cstr(env, jCaption);
    tinyasr_session_set_context((tinyasr_session *)(uintptr_t)sessionHandle, title, desc, caption, score);
    free(caption);
    free(desc);
    free(title);
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeSessionPushPcm16(
    JNIEnv *env, jclass clazz, jlong sessionHandle, jshortArray jPcm, jint offset, jint length) {
    (void)clazz;
    if (sessionHandle == 0) return NULL;
    jshort sstack[PCM_STACK_SAMPLES];
    float fstack[PCM_STACK_SAMPLES];
    float *fbuf = NULL;
    int heap_alloc = 0;
    if (!convert_pcm16_to_f32_buf(env, jPcm, offset, length, fstack, sstack, &fbuf, &heap_alloc)) {
        return NULL;
    }
    const char *json = tinyasr_session_push((tinyasr_session *)(uintptr_t)sessionHandle, fbuf, (size_t)length);
    if (heap_alloc) free(fbuf);
    return cstr_to_jstring_utf8(env, json);
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeSessionFinish(JNIEnv *env, jclass clazz, jlong sessionHandle) {
    (void)clazz;
    if (sessionHandle == 0) return NULL;
    const char *json = tinyasr_session_finish((tinyasr_session *)(uintptr_t)sessionHandle);
    return cstr_to_jstring_utf8(env, json);
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeSessionFree(JNIEnv *env, jclass clazz, jlong sessionHandle) {
    (void)env; (void)clazz;
    if (sessionHandle != 0) {
        tinyasr_session_free((tinyasr_session *)(uintptr_t)sessionHandle);
    }
}

JNIEXPORT jlong JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFileNew(
    JNIEnv *env, jclass clazz, jlong modelsHandle, jstring jLang, jint beam) {
    (void)clazz;
    if (modelsHandle == 0 || jLang == NULL) return 0;
    pin_to_big_cores();
    char *lang = copy_utf8_cstr(env, jLang);
    if (lang == NULL) return 0;
    char err[512] = {0};
    tinyasr_file *f = tinyasr_file_new(
        (const tinyasr_models *)(uintptr_t)modelsHandle,
        lang,
        (uint32_t)(beam >= 0 ? beam : 0),
        err,
        sizeof(err)
    );
    if (f == NULL) {
        LOGE("tinyasr_file_new(%s) failed: %s", lang, err);
    }
    free(lang);
    return (jlong)(uintptr_t)f;
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFileSetContext(
    JNIEnv *env, jclass clazz, jlong fileHandle,
    jstring jTitle, jstring jDesc, jstring jCaption, jfloat score) {
    (void)clazz;
    if (fileHandle == 0) return;
    char *title = copy_utf8_cstr(env, jTitle);
    char *desc = copy_utf8_cstr(env, jDesc);
    char *caption = copy_utf8_cstr(env, jCaption);
    tinyasr_file_set_context((tinyasr_file *)(uintptr_t)fileHandle, title, desc, caption, score);
    free(caption);
    free(desc);
    free(title);
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFilePushPcm16(
    JNIEnv *env, jclass clazz, jlong fileHandle, jshortArray jPcm, jint offset, jint length) {
    (void)clazz;
    if (fileHandle == 0) return;
    jshort sstack[PCM_STACK_SAMPLES];
    float fstack[PCM_STACK_SAMPLES];
    float *fbuf = NULL;
    int heap_alloc = 0;
    if (!convert_pcm16_to_f32_buf(env, jPcm, offset, length, fstack, sstack, &fbuf, &heap_alloc)) {
        return;
    }
    tinyasr_file_push((tinyasr_file *)(uintptr_t)fileHandle, fbuf, (size_t)length);
    if (heap_alloc) free(fbuf);
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFileFinish(JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)env; (void)clazz;
    if (fileHandle != 0) tinyasr_file_finish((tinyasr_file *)(uintptr_t)fileHandle);
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFileNext(JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)clazz;
    if (fileHandle == 0) return NULL;
    const char *json = tinyasr_file_next((tinyasr_file *)(uintptr_t)fileHandle);
    return cstr_to_jstring_utf8(env, json);
}

JNIEXPORT jfloat JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFileProgress(JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)env; (void)clazz;
    if (fileHandle == 0) return -1.0f;
    return tinyasr_file_progress((tinyasr_file *)(uintptr_t)fileHandle);
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeFileFree(JNIEnv *env, jclass clazz, jlong fileHandle) {
    (void)env; (void)clazz;
    if (fileHandle != 0) tinyasr_file_free((tinyasr_file *)(uintptr_t)fileHandle);
}

JNIEXPORT jlong JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeLidLoad(
    JNIEnv *env, jclass clazz, jstring jLidPath, jstring jVadPath, jint threads) {
    (void)clazz;
    if (jLidPath == NULL) return 0;
    pin_to_big_cores();
    char *lidPath = copy_utf8_cstr(env, jLidPath);
    char *vadPath = copy_utf8_cstr(env, jVadPath);
    if (lidPath == NULL) { free(vadPath); return 0; }

    size_t lidLen = 0;
    uint8_t *lidBuf = read_entire_file(lidPath, &lidLen);
    TinylidModel *m = NULL;
    if (lidBuf != NULL) {
        m = tinylid_load(lidBuf, lidLen);
        free(lidBuf);
    }
    if (m != NULL) {
        if (vadPath != NULL && vadPath[0] != '\0') {
            size_t vadLen = 0;
            uint8_t *vadBuf = read_entire_file(vadPath, &vadLen);
            if (vadBuf != NULL) {
                tinylid_set_vad(m, vadBuf, vadLen);
                free(vadBuf);
            }
        }
        int nthreads = (threads > 0 && threads <= 4) ? threads : 2;
        tinylid_set_threads(m, (uint32_t)nthreads);
    } else {
        LOGE("tinylid_load failed for %s", lidPath);
    }

    free(vadPath);
    free(lidPath);
    return (jlong)(uintptr_t)m;
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeLidDetectPcm16(
    JNIEnv *env, jclass clazz, jlong lidHandle, jshortArray jPcm, jint offset, jint length, jstring jCandidates) {
    (void)clazz;
    if (lidHandle == 0) return NULL;
    pin_to_big_cores();
    jshort sstack[PCM_STACK_SAMPLES];
    float fstack[PCM_STACK_SAMPLES];
    float *fbuf = NULL;
    int heap_alloc = 0;
    if (!convert_pcm16_to_f32_buf(env, jPcm, offset, length, fstack, sstack, &fbuf, &heap_alloc)) {
        return NULL;
    }

    char *cands = copy_utf8_cstr(env, jCandidates);
    char langOut[64] = {0};
    float prob = 0.0f;
    int32_t rc = tinylid_detect((const TinylidModel *)(uintptr_t)lidHandle, fbuf, (size_t)length, cands, langOut, sizeof(langOut), &prob);
    if (heap_alloc) free(fbuf);
    free(cands);
    if (rc != 1 || langOut[0] == '\0') return NULL;
    char formatted[96];
    snprintf(formatted, sizeof(formatted), "%s|%.4f", langOut, prob);
    return cstr_to_jstring_utf8(env, formatted);
}

JNIEXPORT void JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeLidFree(JNIEnv *env, jclass clazz, jlong lidHandle) {
    (void)env; (void)clazz;
    if (lidHandle != 0) tinylid_free((TinylidModel *)(uintptr_t)lidHandle);
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_TinyAsrNative_nativeLibraryPath(JNIEnv *env, jclass clazz) {
    (void)clazz;
    Dl_info info;
    if (dladdr((const void *)Java_ly_anoma_hex_speech_TinyAsrNative_nativeLibraryPath, &info) && info.dli_fname) {
        return cstr_to_jstring_utf8(env, info.dli_fname);
    }
    return NULL;
}

/* =========================== Blood Core Native JNI =========================== */

static void log_blood_trap_if_any(const char *fn_name) {
    int32_t code = blood_last_trap_code();
    if (code != 0) {
        const char *msg = blood_last_trap_msg();
        LOGE("Blood trap in %s: code=%d msg=%s", fn_name, code, msg ? msg : "(null)");
    }
}

/* Executes a Blood string-writing export with a 4 KiB stack fast-path (avoids 2x work in common case)
 * and verifies written <= capacity + blood_last_trap_code() before returning UTF-8 jstring. */
#define CALL_BLOOD_STR(ENV, FN_NAME, FALLBACK, CALL_EXPR) do { \
    uint8_t stack_buf[BLOOD_STACK_BUF_SIZE]; \
    blood_thread_enter(); \
    uint8_t *_out = stack_buf; \
    size_t _cap = sizeof(stack_buf); \
    int64_t _n = (CALL_EXPR); \
    log_blood_trap_if_any(FN_NAME); \
    if (_n > 0 && (size_t)_n <= _cap) { \
        blood_thread_leave(); \
        return bytes_to_jstring_utf8((ENV), _out, (size_t)_n); \
    } \
    if (_n > (int64_t)_cap && _n <= (int64_t)(64 * 1024 * 1024)) { \
        _cap = (size_t)_n; \
        _out = (uint8_t *)malloc(_cap); \
        if (_out != NULL) { \
            int64_t _w = (CALL_EXPR); \
            log_blood_trap_if_any(FN_NAME); \
            blood_thread_leave(); \
            jstring _res = (_w > 0 && (size_t)_w <= _cap) ? bytes_to_jstring_utf8((ENV), _out, (size_t)_w) : cstr_to_jstring_utf8((ENV), (FALLBACK)); \
            free(_out); \
            return _res; \
        } \
    } \
    blood_thread_leave(); \
    return (FALLBACK) != NULL ? cstr_to_jstring_utf8((ENV), (FALLBACK)) : NULL; \
} while (0)

JNIEXPORT jint JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    blood_thread_enter();
    uint32_t v = hex_blood_version();
    log_blood_trap_if_any("hex_blood_version");
    blood_thread_leave();
    return (jint)v;
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeCatalogJson(JNIEnv *env, jclass clazz) {
    (void)clazz;
    CALL_BLOOD_STR(env, "hex_blood_catalog_json", "[]", hex_blood_catalog_json(_out, _cap));
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativePackForLang(JNIEnv *env, jclass clazz, jstring jLang) {
    (void)clazz;
    jbyteArray la = NULL;
    const uint8_t *lp = NULL;
    size_t ll = 0;
    if (!get_utf8_bytes(env, jLang, &la, &lp, &ll)) return cstr_to_jstring_utf8(env, "");
    uint8_t out[128] = {0};
    blood_thread_enter();
    int64_t n = hex_blood_pack_for_lang(lp, ll, out, sizeof(out));
    log_blood_trap_if_any("hex_blood_pack_for_lang");
    blood_thread_leave();
    release_utf8_bytes(env, la, lp);
    if (n <= 0 || (size_t)n > sizeof(out)) return cstr_to_jstring_utf8(env, "");
    return bytes_to_jstring_utf8(env, out, (size_t)n);
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeLidCandidates(
    JNIEnv *env, jclass clazz, jstring jInstalled, jstring jPreferred) {
    (void)clazz;
    jbyteArray ia = NULL, pa = NULL;
    const uint8_t *ip = NULL, *pp = NULL;
    size_t il = 0, pl = 0;
    if (!get_utf8_bytes(env, jInstalled, &ia, &ip, &il) || !get_utf8_bytes(env, jPreferred, &pa, &pp, &pl)) {
        release_utf8_bytes(env, pa, pp);
        release_utf8_bytes(env, ia, ip);
        return cstr_to_jstring_utf8(env, "en");
    }
    uint8_t stack_buf[1024];
    blood_thread_enter();
    int64_t n = hex_blood_lid_candidates(ip, il, pp, pl, stack_buf, sizeof(stack_buf));
    log_blood_trap_if_any("hex_blood_lid_candidates");
    jstring res = NULL;
    if (n > 0 && (size_t)n <= sizeof(stack_buf)) {
        blood_thread_leave();
        res = bytes_to_jstring_utf8(env, stack_buf, (size_t)n);
    } else if (n > (int64_t)sizeof(stack_buf) && n <= 65536) {
        uint8_t *buf = (uint8_t *)malloc((size_t)n);
        int64_t w = buf ? hex_blood_lid_candidates(ip, il, pp, pl, buf, (size_t)n) : 0;
        blood_thread_leave();
        res = (buf && w > 0 && w <= n) ? bytes_to_jstring_utf8(env, buf, (size_t)w) : cstr_to_jstring_utf8(env, "en");
        free(buf);
    } else {
        blood_thread_leave();
        res = cstr_to_jstring_utf8(env, "en");
    }
    release_utf8_bytes(env, pa, pp);
    release_utf8_bytes(env, ia, ip);
    return res;
}

JNIEXPORT jbyteArray JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeWavHeader(JNIEnv *env, jclass clazz, jlong dataBytes) {
    (void)clazz;
    uint8_t hdr[44] = {0};
    blood_thread_enter();
    int32_t rc = hex_blood_wav_header_init((uint64_t)(dataBytes > 0 ? dataBytes : 0), hdr, sizeof(hdr));
    log_blood_trap_if_any("hex_blood_wav_header_init");
    blood_thread_leave();
    if (rc != 44) return NULL;
    return bytes_to_jbytearray(env, hdr, 44);
}

JNIEXPORT jlongArray JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeWavValidateHeader(
    JNIEnv *env, jclass clazz, jbyteArray jHeader, jlong fileSize) {
    (void)clazz;
    if (jHeader == NULL) return NULL;
    jsize hlen = (*env)->GetArrayLength(env, jHeader);
    if (hlen < 0) return NULL;
    uint8_t hdr_copy[64] = {0};
    jsize copy_len = hlen > 64 ? 64 : hlen;
    if (copy_len > 0) {
        (*env)->GetByteArrayRegion(env, jHeader, 0, copy_len, (jbyte *)hdr_copy);
        if ((*env)->ExceptionCheck(env)) return NULL;
    }
    uint64_t durationMs = 0;
    blood_thread_enter();
    int32_t status = hex_blood_wav_validate_header(hdr_copy, (size_t)copy_len, (uint64_t)(fileSize > 0 ? fileSize : 0), &durationMs);
    log_blood_trap_if_any("hex_blood_wav_validate_header");
    blood_thread_leave();
    jlong out[2] = { (jlong)status, (jlong)durationMs };
    jlongArray res = (*env)->NewLongArray(env, 2);
    if (res != NULL && !(*env)->ExceptionCheck(env)) {
        (*env)->SetLongArrayRegion(env, res, 0, 2, out);
    }
    return res;
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeMergeEvents(
    JNIEnv *env, jclass clazz, jstring jStateJson, jstring jEventsJson) {
    (void)clazz;
    jbyteArray sa = NULL, ea = NULL;
    const uint8_t *sp = NULL, *ep = NULL;
    size_t sl = 0, el = 0;
    if (!get_utf8_bytes(env, jStateJson, &sa, &sp, &sl) || !get_utf8_bytes(env, jEventsJson, &ea, &ep, &el)) {
        release_utf8_bytes(env, ea, ep);
        release_utf8_bytes(env, sa, sp);
        return NULL;
    }
    uint8_t stack_buf[BLOOD_STACK_BUF_SIZE];
    blood_thread_enter();
    int64_t n = hex_blood_merge_events(sp, sl, ep, el, stack_buf, sizeof(stack_buf));
    log_blood_trap_if_any("hex_blood_merge_events");
    jstring res = NULL;
    if (n > 0 && (size_t)n <= sizeof(stack_buf)) {
        blood_thread_leave();
        res = bytes_to_jstring_utf8(env, stack_buf, (size_t)n);
    } else if (n > (int64_t)sizeof(stack_buf) && n <= (int64_t)(32 * 1024 * 1024)) {
        uint8_t *buf = (uint8_t *)malloc((size_t)n);
        int64_t w = buf ? hex_blood_merge_events(sp, sl, ep, el, buf, (size_t)n) : 0;
        blood_thread_leave();
        res = (buf && w > 0 && w <= n) ? bytes_to_jstring_utf8(env, buf, (size_t)w) : NULL;
        free(buf);
    } else {
        blood_thread_leave();
    }
    release_utf8_bytes(env, ea, ep);
    release_utf8_bytes(env, sa, sp);
    return res;
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeFormatSrt(JNIEnv *env, jclass clazz, jstring jWordsJson) {
    (void)clazz;
    jbyteArray wa = NULL;
    const uint8_t *wp = NULL;
    size_t wl = 0;
    if (!get_utf8_bytes(env, jWordsJson, &wa, &wp, &wl)) return cstr_to_jstring_utf8(env, "");
    uint8_t stack_buf[BLOOD_STACK_BUF_SIZE];
    blood_thread_enter();
    int64_t n = hex_blood_format_srt(wp, wl, stack_buf, sizeof(stack_buf));
    log_blood_trap_if_any("hex_blood_format_srt");
    jstring res = NULL;
    if (n > 0 && (size_t)n <= sizeof(stack_buf)) {
        blood_thread_leave();
        res = bytes_to_jstring_utf8(env, stack_buf, (size_t)n);
    } else if (n > (int64_t)sizeof(stack_buf) && n <= (int64_t)(32 * 1024 * 1024)) {
        uint8_t *buf = (uint8_t *)malloc((size_t)n);
        int64_t w = buf ? hex_blood_format_srt(wp, wl, buf, (size_t)n) : 0;
        blood_thread_leave();
        res = (buf && w > 0 && w <= n) ? bytes_to_jstring_utf8(env, buf, (size_t)w) : cstr_to_jstring_utf8(env, "");
        free(buf);
    } else {
        blood_thread_leave();
        res = cstr_to_jstring_utf8(env, "");
    }
    release_utf8_bytes(env, wa, wp);
    return res;
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeFormatTimestampedTxt(JNIEnv *env, jclass clazz, jstring jWordsJson) {
    (void)clazz;
    jbyteArray wa = NULL;
    const uint8_t *wp = NULL;
    size_t wl = 0;
    if (!get_utf8_bytes(env, jWordsJson, &wa, &wp, &wl)) return cstr_to_jstring_utf8(env, "");
    uint8_t stack_buf[BLOOD_STACK_BUF_SIZE];
    blood_thread_enter();
    int64_t n = hex_blood_format_timestamped_txt(wp, wl, stack_buf, sizeof(stack_buf));
    log_blood_trap_if_any("hex_blood_format_timestamped_txt");
    jstring res = NULL;
    if (n > 0 && (size_t)n <= sizeof(stack_buf)) {
        blood_thread_leave();
        res = bytes_to_jstring_utf8(env, stack_buf, (size_t)n);
    } else if (n > (int64_t)sizeof(stack_buf) && n <= (int64_t)(32 * 1024 * 1024)) {
        uint8_t *buf = (uint8_t *)malloc((size_t)n);
        int64_t w = buf ? hex_blood_format_timestamped_txt(wp, wl, buf, (size_t)n) : 0;
        blood_thread_leave();
        res = (buf && w > 0 && w <= n) ? bytes_to_jstring_utf8(env, buf, (size_t)w) : cstr_to_jstring_utf8(env, "");
        free(buf);
    } else {
        blood_thread_leave();
        res = cstr_to_jstring_utf8(env, "");
    }
    release_utf8_bytes(env, wa, wp);
    return res;
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeSearchHistory(
    JNIEnv *env, jclass clazz, jstring jRecordsJson, jstring jQuery) {
    (void)clazz;
    jbyteArray ra = NULL, qa = NULL;
    const uint8_t *rp = NULL, *qp = NULL;
    size_t rl = 0, ql = 0;
    if (!get_utf8_bytes(env, jRecordsJson, &ra, &rp, &rl) || !get_utf8_bytes(env, jQuery, &qa, &qp, &ql)) {
        release_utf8_bytes(env, qa, qp);
        release_utf8_bytes(env, ra, rp);
        return cstr_to_jstring_utf8(env, "[]");
    }
    uint8_t stack_buf[BLOOD_STACK_BUF_SIZE];
    blood_thread_enter();
    int64_t n = hex_blood_search_history(rp, rl, qp, ql, stack_buf, sizeof(stack_buf));
    log_blood_trap_if_any("hex_blood_search_history");
    jstring res = NULL;
    if (n > 0 && (size_t)n <= sizeof(stack_buf)) {
        blood_thread_leave();
        res = bytes_to_jstring_utf8(env, stack_buf, (size_t)n);
    } else if (n > (int64_t)sizeof(stack_buf) && n <= (int64_t)(32 * 1024 * 1024)) {
        uint8_t *buf = (uint8_t *)malloc((size_t)n);
        int64_t w = buf ? hex_blood_search_history(rp, rl, qp, ql, buf, (size_t)n) : 0;
        blood_thread_leave();
        res = (buf && w > 0 && w <= n) ? bytes_to_jstring_utf8(env, buf, (size_t)w) : cstr_to_jstring_utf8(env, "[]");
        free(buf);
    } else {
        blood_thread_leave();
        res = cstr_to_jstring_utf8(env, "[]");
    }
    release_utf8_bytes(env, qa, qp);
    release_utf8_bytes(env, ra, rp);
    return res;
}

JNIEXPORT jstring JNICALL
Java_ly_anoma_hex_speech_BloodCoreNative_nativeComputeStats(JNIEnv *env, jclass clazz, jstring jRecordsJson) {
    (void)clazz;
    jbyteArray ra = NULL;
    const uint8_t *rp = NULL;
    size_t rl = 0;
    if (!get_utf8_bytes(env, jRecordsJson, &ra, &rp, &rl)) return NULL;
    uint8_t stack_buf[1024];
    blood_thread_enter();
    int64_t n = hex_blood_compute_stats(rp, rl, stack_buf, sizeof(stack_buf));
    log_blood_trap_if_any("hex_blood_compute_stats");
    jstring res = NULL;
    if (n > 0 && (size_t)n <= sizeof(stack_buf)) {
        blood_thread_leave();
        res = bytes_to_jstring_utf8(env, stack_buf, (size_t)n);
    } else {
        blood_thread_leave();
    }
    release_utf8_bytes(env, ra, rp);
    return res;
}
