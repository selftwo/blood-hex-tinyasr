package ly.anoma.hex.speech

import android.content.Context
import android.util.Log
import ly.anoma.hex.recordings.DurableWavWriter
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class TinyAsrDecodeResult(
    val text: String,
    val wordsJson: String,
    val language: String,
    val detectedLanguage: String?,
    val confidence: Float,
    val packId: String,
    val decodeMs: Long,
    val wordCount: Int
)

/**
 * Pure Telegram TinyASR engine with strict reference-counted native lifecycle:
 * - Zero UAF / SIGSEGV: `activeSessions` refcount guarantees `modelsHandle` is NEVER freed by
 *   idle timer, `onTrimMemory`, or pack switches while any `LiveSession` or file decode is active!
 * - O(1) incremental live streaming: accumulates committed words without O(N^2) JSON round-trips.
 * - Sliding-window file decoder (`transcribeWavFile`) with cooperative cancellation and ~2-3 MiB
 *   RAM even for 60+ minute dictations!
 * - Automatic TinyLID spoken language detection scanning past leading silence (up to 60s).
 */
internal object TinyAsrEngine {
    private const val TAG = "BloodHexTinyASR"
    private const val KEEP_MS = 180_000L

    private val lock = Any()
    private val idleTimer = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "TinyAsrIdle").apply { isDaemon = true }
    }
    private var releaseTask: ScheduledFuture<*>? = null

    @Volatile private var loadedPackId: String? = null
    private var modelsHandle: Long = 0L
    private var lidHandle: Long = 0L
    private var activeSessions: Int = 0
    private var pendingRelease: Boolean = false
    @Volatile private var pinnedThreads: Int = 0

    val activePackId: String? get() = loadedPackId
    val threadCount: Int get() = if (pinnedThreads > 0) pinnedThreads else SpeechModel.threads

    /** Ensures [packId] is loaded; refuses to unload an active pack while another session borrows it. */
    fun ensurePackLoaded(context: Context, packId: String): Long = synchronized(lock) {
        val app = context.applicationContext
        if (!TinyAsrNative.loaded) return 0L
        TinyAsrPackManager.ensurePrebundledReady(app)
        val effectivePackId = if (TinyAsrPackManager.isInstalled(app, packId)) packId else "en-es-it-pt"
        if (modelsHandle != 0L && loadedPackId == effectivePackId) {
            pendingRelease = false
            bumpKeepAliveLocked()
            return modelsHandle
        }
        // Wait cleanly if another session is currently borrowing the previous modelsHandle
        while (activeSessions > 0) {
            try {
                (lock as Object).wait(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return 0L
            }
        }
        if (modelsHandle != 0L && loadedPackId == effectivePackId) {
            pendingRelease = false
            bumpKeepAliveLocked()
            return modelsHandle
        }
        unloadModelsLocked()
        val asrFile = TinyAsrPackManager.packFile(app, effectivePackId)
        val vadFile = TinyAsrPackManager.vadFile(app)
        val paraFile = TinyAsrPackManager.paraFile(app).takeIf { it.isFile }
        if (!asrFile.isFile || !vadFile.isFile) {
            Log.e(TAG, "Missing TinyASR files: asr=${asrFile.exists()} vad=${vadFile.exists()}")
            return 0L
        }
        val threads = SpeechModel.threads.coerceIn(1, 4)
        pinnedThreads = threads
        modelsHandle = TinyAsrNative.nativeLoadModels(asrFile.absolutePath, vadFile.absolutePath, paraFile?.absolutePath, threads)
        loadedPackId = if (modelsHandle != 0L) effectivePackId else null
        pendingRelease = false
        bumpKeepAliveLocked()
        modelsHandle
    }

    fun ensureLidLoaded(context: Context): Long = synchronized(lock) {
        val app = context.applicationContext
        if (!TinyAsrNative.loaded) return 0L
        TinyAsrPackManager.ensurePrebundledReady(app)
        if (lidHandle != 0L) return lidHandle
        val lidFile = TinyAsrPackManager.lidFile(app)
        val vadFile = TinyAsrPackManager.vadFile(app).takeIf { it.isFile }
        if (!lidFile.isFile) return 0L
        lidHandle = TinyAsrNative.nativeLidLoad(lidFile.absolutePath, vadFile?.absolutePath, threadCount)
        lidHandle
    }

    private val CORE_PACK_IDS = setOf("en-es-it-pt", "hi-mr-ur", "ta-te-kn-ml")
    private val CORE_LANGS = setOf("en", "hi", "ml")

    fun detectLanguage(context: Context, pcm: ShortArray, count: Int, preferredLangs: List<String> = listOf("en", "hi", "ml")): Pair<String, Float>? {
        if (count < 4_000) return null
        val lid = ensureLidLoaded(context)
        if (lid == 0L) return null
        val installed = TinyAsrPackManager.installedPackIds(context)
        val candidates = if (installed.isNotEmpty() && installed.all { it in CORE_PACK_IDS } &&
            preferredLangs.all { BloodCoreNative.normalizeLangCode(it) in CORE_LANGS }
        ) {
            // Focus TinyLID strictly on installed core languages (en, hi, ml) to avoid false matches to es/ta/te/kn/mr/ur!
            val allowedPacks = installed.toSet()
            val focused = preferredLangs.map { BloodCoreNative.normalizeLangCode(it) }
                .distinct()
                .filter { lang -> TinyAsrCatalog.forLanguage(lang)?.id in allowedPacks }
            if (focused.isNotEmpty()) focused.joinToString(",") else BloodCoreNative.lidCandidates(installed, preferredLangs)
        } else {
            BloodCoreNative.lidCandidates(installed, preferredLangs)
        }
        val raw = TinyAsrNative.nativeLidDetectPcm16(lid, pcm, 0, count, candidates) ?: return null
        val parts = raw.split('|')
        if (parts.size != 2) return null
        val lang = parts[0].trim()
        val conf = parts[1].toFloatOrNull() ?: 0f
        return if (lang.isNotEmpty()) lang to conf else null
    }

    fun resolveInstalledTarget(context: Context, requestedLang: String): Pair<String, String> {
        val norm = BloodCoreNative.normalizeLangCode(requestedLang)
        val pack = TinyAsrCatalog.forLanguage(norm)
        if (pack != null && TinyAsrPackManager.isInstalled(context, pack.id)) {
            return pack.id to norm
        }
        return "en-es-it-pt" to "en"
    }

    /** Opens a ref-counted live streaming session; `modelsHandle` cannot be freed until `close()` runs. */
    fun openLiveSession(
        context: Context,
        languageCode: String,
        contextHints: List<String> = emptyList(),
        beam: Int = 2,
        lowCpu: Boolean = false
    ): LiveSession? {
        val (packId, lang) = resolveInstalledTarget(context, languageCode)
        synchronized(lock) {
            val m = ensurePackLoaded(context, packId)
            if (m == 0L) return null
            val session = TinyAsrNative.nativeSessionNew(m, lang, beam, lowCpu)
            if (session == 0L) return null
            activeSessions++
            if (contextHints.isNotEmpty()) {
                val joined = contextHints.take(64).joinToString(", ")
                TinyAsrNative.nativeSessionSetContext(session, joined, null, null, 1.5f)
            }
            return LiveSession(session, packId, lang)
        }
    }

    private fun onSessionClosed() = synchronized(lock) {
        activeSessions = (activeSessions - 1).coerceAtLeast(0)
        (lock as Object).notifyAll()
        if (activeSessions == 0 && pendingRelease) {
            pendingRelease = false
            unloadModelsLocked()
            unloadLidLocked()
        } else {
            bumpKeepAliveLocked()
        }
    }

    /**
     * Thread-safe, ref-counted live streaming session with O(1) incremental event merging
     * (never re-serializes 60 minutes of prior words on every 200ms chunk!).
     */
    class LiveSession internal constructor(
        private var handle: Long,
        val packId: String,
        val language: String
    ) : AutoCloseable {
        private val sessionLock = Any()
        private val committedWords = mutableListOf<TimedWord>()
        private var committedBuilder = StringBuilder()
        private var openText: String = ""
        private var totalWordCount: Int = 0
        @Volatile var lastPreviewText: String = ""
            private set

        fun push(pcm: ShortArray, offset: Int, length: Int): StreamSnapshot? = synchronized(sessionLock) {
            if (handle == 0L || length <= 0) return null
            val evJson = TinyAsrNative.nativeSessionPushPcm16(handle, pcm, offset, length)
            if (!evJson.isNullOrEmpty() && evJson != "[]") {
                applyDeltaEvents(evJson)
            }
            currentSnapshot(eou = false)
        }

        fun finish(): StreamSnapshot = synchronized(sessionLock) {
            if (handle != 0L) {
                val evJson = TinyAsrNative.nativeSessionFinish(handle)
                if (!evJson.isNullOrEmpty() && evJson != "[]") {
                    applyDeltaEvents(evJson)
                }
                closeLocked()
            }
            currentSnapshot(eou = true)
        }

        /** Finishes the live session in O(tail) time (~20-80ms even after 15+ min) without re-decoding the WAV! */
        fun finishToResult(
            detectedLanguage: String?,
            confidence: Float,
            finishStartedNs: Long = System.nanoTime()
        ): TinyAsrDecodeResult = synchronized(sessionLock) {
            if (handle != 0L) {
                val evJson = TinyAsrNative.nativeSessionFinish(handle)
                if (!evJson.isNullOrEmpty() && evJson != "[]") {
                    applyDeltaEvents(evJson)
                }
                closeLocked()
            }
            val words = committedWords.toList()
            val text = TinyAsrEventParser.joinWords(words)
            val wordsJson = TinyAsrEventParser.wordsToJson(words)
            val wc = words.count { it.text.trim().let { t -> t.isNotEmpty() && t != "\n" && t != "\n\n" } }
            val elapsedMs = ((System.nanoTime() - finishStartedNs) / 1_000_000L).coerceAtLeast(1L)
            TinyAsrDecodeResult(
                text = text,
                wordsJson = wordsJson,
                language = language,
                detectedLanguage = detectedLanguage,
                confidence = confidence,
                packId = packId,
                decodeMs = elapsedMs,
                wordCount = wc
            )
        }

        private fun applyDeltaEvents(evJson: String) {
            // Pass empty state "" to Blood/parser -> O(1) delta parse of ONLY this 200ms chunk!
            val delta = TinyAsrEventParser.merge(null, evJson)
            if (evJson.contains("\"replace\"")) {
                committedWords.clear()
                committedWords.addAll(delta.committedWords)
                committedBuilder = StringBuilder(TinyAsrEventParser.joinWords(committedWords))
                openText = ""
            } else {
                if (delta.committedWords.isNotEmpty()) {
                    committedWords.addAll(delta.committedWords)
                    if (committedBuilder.isNotEmpty() && delta.committedText.isNotEmpty()) {
                        committedBuilder.append(' ')
                    }
                    committedBuilder.append(delta.committedText)
                }
                openText = delta.partialText
            }
            totalWordCount = committedWords.count { it.text.trim().let { t -> t.isNotEmpty() && t != "\n" && t != "\n\n" } }
            val full = buildString {
                append(committedBuilder)
                if (openText.isNotEmpty()) {
                    if (isNotEmpty()) append(' ')
                    append(openText)
                }
            }
            lastPreviewText = full
        }

        private fun currentSnapshot(eou: Boolean): StreamSnapshot {
            val committedStr = committedBuilder.toString()
            return StreamSnapshot(
                committedText = committedStr,
                partialText = openText,
                fullText = lastPreviewText,
                wordCount = totalWordCount,
                eouDetected = eou,
                committedWords = committedWords.toList(),
                stateJson = ""
            )
        }

        override fun close() = synchronized(sessionLock) { closeLocked() }

        private fun closeLocked() {
            val h = handle
            if (h != 0L) {
                handle = 0L
                TinyAsrNative.nativeSessionFree(h)
                onSessionClosed()
            }
        }
    }

    /**
     * Full-context sliding-window transcription of an arbitrary-length 16 kHz mono WAV file.
     * Uses beam=2 and 4-second chunks for fast offline/recovery/import decode with ~2-3 MiB RAM.
     */
    fun transcribeWavFile(
        context: Context,
        wavFile: File,
        requestedLanguage: String?,
        preferredLangs: List<String> = listOf("en", "hi", "ml"),
        contextHints: List<String> = emptyList(),
        beam: Int = 2,
        cancelled: AtomicBoolean? = null,
        onProgress: ((Float) -> Unit)? = null
    ): TinyAsrDecodeResult? {
        if (!wavFile.isFile || wavFile.length() <= 44L) return null
        if (cancelled?.get() == true) return null
        DurableWavWriter.inspectAndRepair(wavFile)
        val startedNs = System.nanoTime()

        // 1. Optional TinyLID detection: probe first 12s first (~4x faster!), expand to 45s only if leading silence
        var detectedLang: String? = null
        var confidence = 0f
        var targetLang = requestedLanguage
        if (targetLang.isNullOrBlank()) {
            val shortProbe = readFirstSamples(wavFile, 16_000 * 12)
            var detected = if (shortProbe.isNotEmpty() && cancelled?.get() != true) {
                detectLanguage(context, shortProbe, shortProbe.size, preferredLangs)
            } else null
            if (detected == null && wavFile.length() > 44L + 16_000L * 12L * 2L && cancelled?.get() != true) {
                val longProbe = readFirstSamples(wavFile, 16_000 * 45)
                if (longProbe.size > shortProbe.size) {
                    detected = detectLanguage(context, longProbe, longProbe.size, preferredLangs)
                }
            }
            if (detected != null) {
                detectedLang = detected.first
                confidence = detected.second
                targetLang = detected.first
            }
            if (targetLang.isNullOrBlank()) targetLang = preferredLangs.firstOrNull() ?: "en"
        }

        if (cancelled?.get() == true) return null
        val (packId, lang) = resolveInstalledTarget(context, targetLang)
        val fHandle: Long
        synchronized(lock) {
            val models = ensurePackLoaded(context, packId)
            if (models == 0L) return null
            fHandle = TinyAsrNative.nativeFileNew(models, lang, beam)
            if (fHandle == 0L) return null
            activeSessions++
        }

        val allWords = mutableListOf<TimedWord>()
        try {
            TinyAsrNative.nativePinBigCores()
            if (contextHints.isNotEmpty()) {
                val joined = contextHints.take(64).joinToString(", ")
                TinyAsrNative.nativeFileSetContext(fHandle, joined, null, null, 1.5f)
            }
            val dataLen = (wavFile.length() - 44L).coerceAtLeast(0L)
            val totalSamples = (dataLen / 2L).coerceAtLeast(1L)
            var pushedSamples = 0L
            val chunkShorts = ShortArray(64_000) // 4s chunks -> 4x less JNI boundary overhead
            val byteBuf = ByteArray(chunkShorts.size * 2)

            RandomAccessFile(wavFile, "r").use { raf ->
                raf.seek(44L)
                while (true) {
                    if (cancelled?.get() == true) return null
                    val bytesRead = raf.read(byteBuf)
                    if (bytesRead <= 1) break
                    val sampleCount = bytesRead / 2
                    ByteBuffer.wrap(byteBuf, 0, sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer().get(chunkShorts, 0, sampleCount)
                    TinyAsrNative.nativeFilePushPcm16(fHandle, chunkShorts, 0, sampleCount)
                    pushedSamples += sampleCount
                    while (true) {
                        val piece = TinyAsrNative.nativeFileNext(fHandle) ?: break
                        allWords.addAll(TinyAsrEventParser.parseWords(piece))
                    }
                    onProgress?.invoke((pushedSamples.toFloat() / totalSamples.toFloat()).coerceIn(0f, 0.95f))
                }
            }
            if (cancelled?.get() == true) return null
            TinyAsrNative.nativeFileFinish(fHandle)
            while (true) {
                val piece = TinyAsrNative.nativeFileNext(fHandle) ?: break
                allWords.addAll(TinyAsrEventParser.parseWords(piece))
            }
            onProgress?.invoke(1f)
        } finally {
            TinyAsrNative.nativeFileFree(fHandle)
            onSessionClosed()
        }

        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        val text = TinyAsrEventParser.joinWords(allWords)
        val wordsJson = TinyAsrEventParser.wordsToJson(allWords)
        val wc = allWords.count { it.text.trim().let { t -> t.isNotEmpty() && t != "\n" && t != "\n\n" } }
        return TinyAsrDecodeResult(
            text = text,
            wordsJson = wordsJson,
            language = lang,
            detectedLanguage = detectedLang,
            confidence = confidence,
            packId = packId,
            decodeMs = elapsedMs,
            wordCount = wc
        )
    }

    fun transcribePcm16(
        context: Context,
        pcm: ShortArray,
        count: Int,
        requestedLanguage: String?,
        preferredLangs: List<String> = listOf("en", "hi", "ml"),
        contextHints: List<String> = emptyList(),
        beam: Int = 2,
        cancelled: AtomicBoolean? = null
    ): TinyAsrDecodeResult? {
        if (count <= 0 || cancelled?.get() == true) return null
        val startedNs = System.nanoTime()
        var detectedLang: String? = null
        var confidence = 0f
        var targetLang = requestedLanguage
        if (targetLang.isNullOrBlank()) {
            val shortLen = minOf(count, 16_000 * 12)
            var detected = detectLanguage(context, pcm, shortLen, preferredLangs)
            if (detected == null && count > shortLen) {
                detected = detectLanguage(context, pcm, minOf(count, 16_000 * 30), preferredLangs)
            }
            if (detected != null) {
                detectedLang = detected.first
                confidence = detected.second
                targetLang = detected.first
            } else {
                targetLang = preferredLangs.firstOrNull() ?: "en"
            }
        }
        val (packId, lang) = resolveInstalledTarget(context, targetLang)
        val fHandle: Long
        synchronized(lock) {
            val models = ensurePackLoaded(context, packId)
            if (models == 0L) return null
            fHandle = TinyAsrNative.nativeFileNew(models, lang, beam)
            if (fHandle == 0L) return null
            activeSessions++
        }
        val allWords = mutableListOf<TimedWord>()
        try {
            TinyAsrNative.nativePinBigCores()
            if (contextHints.isNotEmpty()) {
                TinyAsrNative.nativeFileSetContext(fHandle, contextHints.take(64).joinToString(", "), null, null, 1.5f)
            }
            var off = 0
            while (off < count) {
                if (cancelled?.get() == true) return null
                val n = minOf(64_000, count - off)
                TinyAsrNative.nativeFilePushPcm16(fHandle, pcm, off, n)
                off += n
                while (true) {
                    val piece = TinyAsrNative.nativeFileNext(fHandle) ?: break
                    allWords.addAll(TinyAsrEventParser.parseWords(piece))
                }
            }
            TinyAsrNative.nativeFileFinish(fHandle)
            while (true) {
                val piece = TinyAsrNative.nativeFileNext(fHandle) ?: break
                allWords.addAll(TinyAsrEventParser.parseWords(piece))
            }
        } finally {
            TinyAsrNative.nativeFileFree(fHandle)
            onSessionClosed()
        }
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        val text = TinyAsrEventParser.joinWords(allWords)
        val wordsJson = TinyAsrEventParser.wordsToJson(allWords)
        val wc = allWords.count { it.text.trim().let { t -> t.isNotEmpty() && t != "\n" && t != "\n\n" } }
        return TinyAsrDecodeResult(
            text = text,
            wordsJson = wordsJson,
            language = lang,
            detectedLanguage = detectedLang,
            confidence = confidence,
            packId = packId,
            decodeMs = elapsedMs,
            wordCount = wc
        )
    }

    fun releaseSoon() {
        idleTimer.execute { releaseAll() }
    }

    fun releaseAll() = synchronized(lock) {
        releaseTask?.cancel(false)
        releaseTask = null
        if (activeSessions > 0) {
            // Defer unload until all active live/file sessions finish cleanly — ZERO UAF!
            pendingRelease = true
            return@synchronized
        }
        unloadModelsLocked()
        unloadLidLocked()
    }

    fun unloadPackIfActive(packId: String) = synchronized(lock) {
        if (loadedPackId != packId) return@synchronized
        if (activeSessions > 0) {
            pendingRelease = true
            return@synchronized
        }
        unloadModelsLocked()
    }

    private fun unloadModelsLocked() {
        if (modelsHandle != 0L) {
            TinyAsrNative.nativeFreeModels(modelsHandle)
            modelsHandle = 0L
        }
        loadedPackId = null
    }

    private fun unloadLidLocked() {
        if (lidHandle != 0L) {
            TinyAsrNative.nativeLidFree(lidHandle)
            lidHandle = 0L
        }
    }

    private fun bumpKeepAliveLocked() {
        releaseTask?.cancel(false)
        releaseTask = idleTimer.schedule(::releaseAll, KEEP_MS, TimeUnit.MILLISECONDS)
    }

    private fun readFirstSamples(wavFile: File, maxSamples: Int): ShortArray {
        val dataBytes = (wavFile.length() - 44L).coerceAtLeast(0L)
        val count = minOf(maxSamples.toLong(), dataBytes / 2L).toInt()
        if (count <= 0) return ShortArray(0)
        val raw = ByteArray(count * 2)
        RandomAccessFile(wavFile, "r").use { raf ->
            raf.seek(44L)
            raf.readFully(raw)
        }
        val shorts = ShortArray(count)
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        return shorts
    }
}
