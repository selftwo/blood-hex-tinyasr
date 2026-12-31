package ly.anoma.hex.speech

/**
 * JNI bindings to Telegram's TinyASR Rust library (`libtinyasr.a` linked into `libhextinyasr.so`).
 * Zero Whisper, zero Parakeet — pure quantized INT4 Zipformer + Silero VAD + TinyPar + TinyLID.
 */
internal object TinyAsrNative {
    @Volatile var loaded: Boolean = false
        private set

    init {
        loaded = try {
            System.loadLibrary("hexblood")
            System.loadLibrary("hextinyasr")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativePinBigCores(): Int

    @JvmStatic external fun nativeLoadModels(asrPath: String, vadPath: String, paraPath: String?, threads: Int): Long
    @JvmStatic external fun nativeFreeModels(handle: Long)
    @JvmStatic external fun nativeModelLanguages(handle: Long): Array<String>?

    @JvmStatic external fun nativeSessionNew(modelsHandle: Long, lang: String, beam: Int, lowCpu: Boolean): Long
    @JvmStatic external fun nativeSessionSetContext(
        sessionHandle: Long, title: String?, description: String?, caption: String?, score: Float
    )
    @JvmStatic external fun nativeSessionPushPcm16(sessionHandle: Long, pcm: ShortArray, offset: Int, length: Int): String?
    @JvmStatic external fun nativeSessionFinish(sessionHandle: Long): String?
    @JvmStatic external fun nativeSessionFree(sessionHandle: Long)

    @JvmStatic external fun nativeFileNew(modelsHandle: Long, lang: String, beam: Int): Long
    @JvmStatic external fun nativeFileSetContext(
        fileHandle: Long, title: String?, description: String?, caption: String?, score: Float
    )
    @JvmStatic external fun nativeFilePushPcm16(fileHandle: Long, pcm: ShortArray, offset: Int, length: Int)
    @JvmStatic external fun nativeFileFinish(fileHandle: Long)
    @JvmStatic external fun nativeFileNext(fileHandle: Long): String?
    @JvmStatic external fun nativeFileProgress(fileHandle: Long): Float
    @JvmStatic external fun nativeFileFree(fileHandle: Long)

    @JvmStatic external fun nativeLidLoad(lidPath: String, vadPath: String?, threads: Int): Long
    @JvmStatic external fun nativeLidDetectPcm16(
        lidHandle: Long, pcm: ShortArray, offset: Int, length: Int, candidates: String?
    ): String?
    @JvmStatic external fun nativeLidFree(lidHandle: Long)

    @JvmStatic external fun nativeLibraryPath(): String?
}
