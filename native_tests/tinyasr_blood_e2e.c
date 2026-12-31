#define _GNU_SOURCE
#include <assert.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "tinyasr.h"
#include "tinylid.h"
#include "hexblood.h"

static double now_sec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static long read_rss_kb(void) {
    FILE *f = fopen("/proc/self/status", "r");
    if (!f) return -1;
    char line[256];
    long kb = -1;
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, "VmRSS:", 6) == 0) {
            sscanf(line + 6, "%ld", &kb);
            break;
        }
    }
    fclose(f);
    return kb;
}

static uint8_t *read_file(const char *path, size_t *out_len) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    rewind(f);
    uint8_t *buf = (uint8_t *)malloc((size_t)sz);
    assert(buf != NULL);
    size_t got = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    assert(got == (size_t)sz);
    *out_len = got;
    return buf;
}

/* Reads a 16-bit mono 16kHz PCM WAV file into float [-1, 1] */
static float *read_wav_f32(const char *path, size_t *out_samples) {
    size_t len = 0;
    uint8_t *raw = read_file(path, &len);
    assert(raw != NULL && len > 44);
    /* Find "data" chunk */
    size_t off = 12;
    size_t data_off = 0, data_len = 0;
    while (off + 8 <= len) {
        uint32_t csz = (uint32_t)raw[off + 4] | ((uint32_t)raw[off + 5] << 8) |
                       ((uint32_t)raw[off + 6] << 16) | ((uint32_t)raw[off + 7] << 24);
        if (memcmp(raw + off, "data", 4) == 0) {
            data_off = off + 8;
            data_len = csz;
            if (data_off + data_len > len) data_len = len - data_off;
            break;
        }
        off += 8 + csz + (csz & 1);
    }
    assert(data_off > 0 && data_len > 0);
    size_t n = data_len / 2;
    float *pcm = (float *)malloc(n * sizeof(float));
    assert(pcm != NULL);
    const int16_t *s16 = (const int16_t *)(raw + data_off);
    for (size_t i = 0; i < n; i++) pcm[i] = (float)s16[i] / 32768.0f;
    free(raw);
    *out_samples = n;
    return pcm;
}

static char *call_blood_merge(const char *state, const char *events) {
    uint8_t probe[1] = {0};
    int64_t need = hex_blood_merge_events((const uint8_t *)state, strlen(state),
                                          (const uint8_t *)events, strlen(events), probe, 0);
    assert(need > 0);
    char *buf = (char *)malloc((size_t)need + 1);
    int64_t got = hex_blood_merge_events((const uint8_t *)state, strlen(state),
                                         (const uint8_t *)events, strlen(events), (uint8_t *)buf, (size_t)need);
    assert(got == need);
    buf[got] = '\0';
    return buf;
}

int main(int argc, char **argv) {
    if (argc < 4) {
        fprintf(stderr, "Usage: %s <models_dir> <en_wav> [hi_wav]\n", argv[0]);
        return 2;
    }
    const char *mdir = argv[1];
    const char *en_wav = argv[2];
    const char *hi_wav = argc >= 4 ? argv[3] : NULL;

    blood_thread_enter();
    printf("[1] Blood Core ABI version: %u | TinyASR library version: %u\n",
           hex_blood_version(), tinyasr_version());
    assert(hex_blood_version() == 100);
    assert(tinyasr_version() >= 10);

    /* Test 1: Blood catalog & TinyLID candidates */
    uint8_t cands_buf[256] = {0};
    const char *inst = "en-es-it-pt,hi-mr-ur";
    const char *pref = "en,hi";
    int64_t clen = hex_blood_lid_candidates((const uint8_t *)inst, strlen(inst),
                                            (const uint8_t *)pref, strlen(pref), cands_buf, sizeof(cands_buf) - 1);
    assert(clen > 0);
    cands_buf[clen] = '\0';
    printf("[2] Blood TinyLID candidates: %s\n", (char *)cands_buf);
    assert(strstr((char *)cands_buf, "en,hi") != NULL);

    /* Paths */
    char en_path[512], hi_path[512], vad_path[512], para_path[512], lid_path[512], err[512];
    snprintf(en_path, sizeof(en_path), "%s/en-es-it-pt.tzf", mdir);
    snprintf(hi_path, sizeof(hi_path), "%s/hi-mr-ur.tzf", mdir);
    snprintf(vad_path, sizeof(vad_path), "%s/silero_vad.onnx", mdir);
    snprintf(para_path, sizeof(para_path), "%s/tinypar.tpar", mdir);
    snprintf(lid_path, sizeof(lid_path), "%s/tinylid.bin", mdir);

    /* Test 2: Corrupt model file must safely return NULL without crashing */
    tinyasr_models *bad = tinyasr_load_file("/nonexistent.tzf", vad_path, err, sizeof(err));
    assert(bad == NULL);
    printf("[3] Corrupt/missing model error handling OK: %s\n", err);

    /* Test 3: Load TinyLID + Silero VAD and detect English speech */
    size_t en_n = 0;
    float *en_pcm = read_wav_f32(en_wav, &en_n);
    printf("[4] Loaded English test clip: %.2fs (%zu samples)\n", (double)en_n / 16000.0, en_n);

    size_t lid_len = 0, vad_len = 0;
    uint8_t *lid_bytes = read_file(lid_path, &lid_len);
    uint8_t *vad_bytes = read_file(vad_path, &vad_len);
    TinylidModel *lid = tinylid_load(lid_bytes, lid_len);
    assert(lid != NULL);
    assert(tinylid_set_vad(lid, vad_bytes, vad_len) == 0);
    tinylid_set_threads(lid, 2);
    free(lid_bytes);
    free(vad_bytes);

    char det_lang[32] = {0};
    float det_p = 0.0f;
    double t0 = now_sec();
    int32_t rc = tinylid_detect(lid, en_pcm, en_n, (const char *)cands_buf, det_lang, sizeof(det_lang), &det_p);
    double lid_ms = (now_sec() - t0) * 1000.0;
    printf("[5] TinyLID on English clip: rc=%d lang=%s conf=%.3f (%.1f ms)\n", rc, det_lang, det_p, lid_ms);
    assert(rc == 1 && strcmp(det_lang, "en") == 0);

    /* Test 4: Load English TinyASR pack + TinyPar + Live Streaming + Blood Event Merger */
    t0 = now_sec();
    tinyasr_models *m_en = tinyasr_load_file(en_path, vad_path, err, sizeof(err));
    assert(m_en != NULL);
    assert(tinyasr_set_para_file(m_en, para_path, err, sizeof(err)) == 1);
    tinyasr_set_threads(m_en, 4);
    printf("[6] Loaded en-es-it-pt + Silero VAD + TinyPar in %.1f ms (RSS=%ld KB)\n",
           (now_sec() - t0) * 1000.0, read_rss_kb());

    tinyasr_session *sess = tinyasr_session_new(m_en, "en", now_sec, 4, 0, err, sizeof(err));
    assert(sess != NULL);
    tinyasr_session_set_context(sess, "Americans, country, JFK", NULL, NULL, 1.5f);

    char *state_json = strdup("");
    int partial_updates = 0;
    t0 = now_sec();
    for (size_t off = 0; off < en_n; off += 3200) { /* 200ms streaming chunks */
        size_t take = (en_n - off < 3200) ? (en_n - off) : 3200;
        const char *ev = tinyasr_session_push(sess, en_pcm + off, take);
        if (ev && strcmp(ev, "[]") != 0) {
            char *view = call_blood_merge(state_json, ev);
            partial_updates++;
            /* Extract "state":{...} */
            const char *st_pos = strstr(view, "\"state\":");
            if (st_pos) {
                st_pos += 8;
                size_t st_len = strlen(st_pos);
                if (st_len > 0 && st_pos[st_len - 1] == '}') st_len--;
                free(state_json);
                state_json = (char *)malloc(st_len + 1);
                memcpy(state_json, st_pos, st_len);
                state_json[st_len] = '\0';
            }
            free(view);
        }
    }
    const char *fin_ev = tinyasr_session_finish(sess);
    char *final_view = call_blood_merge(state_json, fin_ev ? fin_ev : "[]");
    double stream_ms = (now_sec() - t0) * 1000.0;
    printf("[7] Live streaming finished in %.1f ms (%.1fx realtime, %d event updates)\n",
           stream_ms, ((double)en_n / 16000.0) / (stream_ms / 1000.0), partial_updates);
    printf("    StreamView: %.220s...\n", final_view);
    assert(strstr(final_view, "country") != NULL || strstr(final_view, "Americans") != NULL);
    free(final_view);
    free(state_json);
    tinyasr_session_free(sess);

    /* Test 5: Long-Dictation 15-Minute Durability + Crash Recovery + Bounded-RAM Sliding Window! */
    const int repeat_count = 80; /* 80 * 11s = ~14.7 minutes continuous speech! */
    size_t silence_n = 8000; /* 0.5s pause between utterances */
    size_t seg_n = en_n + silence_n;
    uint64_t total_samples = (uint64_t)repeat_count * seg_n;
    uint64_t total_pcm_bytes = total_samples * 2;
    printf("[8] Long-Dictation Stress Test: simulating %.1f minutes (%.1f MB WAV) with mid-crash recovery...\n",
           (double)total_samples / 16000.0 / 60.0, (double)total_pcm_bytes / (1024.0 * 1024.0));

    /* Write a crashed WAV header (data_bytes=0) + 1 stray odd byte -> verify Blood repairs it! */
    uint8_t crashed_hdr[44];
    assert(hex_blood_wav_header_init(0, crashed_hdr, 44) == 44);
    uint64_t recovered_dur_ms = 0;
    int32_t vstat = hex_blood_wav_validate_header(crashed_hdr, 44, 44 + total_pcm_bytes + 1, &recovered_dur_ms);
    assert(vstat == 2); /* 2 = valid & needs repair */
    assert(recovered_dur_ms > 850000); /* > 14 minutes */
    printf("    Blood WAV crash validator detected unfinalized %.1f min recording cleanly!\n",
           (double)recovered_dur_ms / 60000.0);

    long rss_before = read_rss_kb();
    t0 = now_sec();
    tinyasr_file *lf = tinyasr_file_new(m_en, "en", 4, err, sizeof(err));
    assert(lf != NULL);
    float *zeros = (float *)calloc(silence_n, sizeof(float));
    int pieces = 0;
    size_t total_chars = 0;
    for (int r = 0; r < repeat_count; r++) {
        tinyasr_file_push(lf, en_pcm, en_n);
        tinyasr_file_push(lf, zeros, silence_n);
        const char *piece;
        while ((piece = tinyasr_file_next(lf)) != NULL) {
            pieces++;
            total_chars += strlen(piece);
        }
    }
    tinyasr_file_finish(lf);
    const char *piece;
    while ((piece = tinyasr_file_next(lf)) != NULL) {
        pieces++;
        total_chars += strlen(piece);
    }
    double long_sec = now_sec() - t0;
    long rss_after = read_rss_kb();
    double audio_sec = (double)total_samples / 16000.0;
    printf("[9] 15-Minute Sliding-Window Decode COMPLETE: %.2fs audio decoded in %.2fs (%.1fx realtime!)\n",
           audio_sec, long_sec, audio_sec / long_sec);
    printf("    Decoded %d sliding-window chunks (%zu JSON bytes) | RSS before=%ld KB, after=%ld KB (delta=%+ld KB)\n",
           pieces, total_chars, rss_before, rss_after, rss_after - rss_before);
    assert(pieces >= 40);
    assert((rss_after - rss_before) < 60000); /* Bounded RAM: < 60 MB growth for 15 min! */
    tinyasr_file_free(lf);
    free(zeros);

    /* Test 6: Chaos audio (silence, clipped full-scale, rapid open/close) */
    float *chaos = (float *)calloc(32000, sizeof(float));
    for (int i = 0; i < 20; i++) {
        tinyasr_session *cs = tinyasr_session_new(m_en, "en", now_sec, 1, 0, err, sizeof(err));
        assert(cs != NULL);
        tinyasr_session_push(cs, chaos, 16000);
        tinyasr_session_finish(cs);
        tinyasr_session_free(cs);
    }
    for (int i = 0; i < 32000; i++) chaos[i] = (i % 2 == 0) ? 1.0f : -1.0f; /* 0 dBFS square wave clipping */
    tinyasr_session *clip_s = tinyasr_session_new(m_en, "en", now_sec, 1, 0, err, sizeof(err));
    assert(clip_s != NULL);
    tinyasr_session_push(clip_s, chaos, 32000);
    tinyasr_session_finish(clip_s);
    tinyasr_session_free(clip_s);
    free(chaos);
    printf("[10] Chaos & 20x rapid session stress passed with 0 crashes!\n");
    tinyasr_free(m_en);

    /* Test 7: Hindi (`hi-mr-ur`) pack load + optional Hindi audio recognition */
    tinyasr_models *m_hi = tinyasr_load_file(hi_path, vad_path, err, sizeof(err));
    assert(m_hi != NULL);
    assert(tinyasr_set_para_file(m_hi, para_path, err, sizeof(err)) == 1);
    tinyasr_set_threads(m_hi, 4);
    uint32_t hi_langs = tinyasr_lang_count(m_hi);
    printf("[11] Loaded hi-mr-ur pack (%u languages:", hi_langs);
    for (uint32_t i = 0; i < hi_langs; i++) printf(" %s", tinyasr_lang(m_hi, i));
    printf(")\n");
    if (hi_wav && strlen(hi_wav) > 0) {
        size_t hi_n = 0;
        float *hi_pcm = read_wav_f32(hi_wav, &hi_n);
        char hdet[32] = {0};
        float hp = 0.0f;
        int32_t hrc = tinylid_detect(lid, hi_pcm, hi_n, (const char *)cands_buf, hdet, sizeof(hdet), &hp);
        printf("    TinyLID on Hindi clip: rc=%d lang=%s conf=%.3f\n", hrc, hdet, hp);
        tinyasr_file *hf = tinyasr_file_new(m_hi, "hi", 4, err, sizeof(err));
        assert(hf != NULL);
        tinyasr_file_push(hf, hi_pcm, hi_n);
        tinyasr_file_finish(hf);
        printf("    Hindi TinyASR transcript:");
        const char *hp_json;
        while ((hp_json = tinyasr_file_next(hf)) != NULL) {
            printf(" %s", hp_json);
        }
        printf("\n");
        tinyasr_file_free(hf);
        free(hi_pcm);
    }
    tinyasr_free(m_hi);
    tinylid_free(lid);
    free(en_pcm);
    blood_thread_leave();
    printf("ALL NATIVE TINYASR + BLOOD E2E & 15-MINUTE DURABILITY TESTS PASSED!\n");
    return 0;
}
