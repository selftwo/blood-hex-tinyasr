package ly.anoma.hex.speech

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** A dictation's text (null when it failed), the note that goes with it, if any, and the language TinyLID
 * chose for it among several ([spoken]; null when it chose none), plus word timestamps & recording metadata. */
internal class Heard(
    val text: String?,
    val note: String? = null,
    val spoken: DictationLanguage? = null,
    val wordsJson: String = "[]",
    val packId: String = "en-es-it-pt",
    val detectedLanguage: String? = null,
    val confidence: Float = 0f,
    val decodeMs: Long = 0L,
    val wordCount: Int = 0
)

internal interface Recognizer {
    /** Preloads the TinyASR pack [options] dictate with while recording starts. */
    fun prepare(options: SpeechOptions): Boolean = false
    /** [job] names this decode, so [abort] can stop it. */
    fun decode(pcm: ShortArray, count: Int, options: SpeechOptions, job: Long = 0): Heard
    /** Full-context sliding-window transcription of a durable WAV file (supports hour-long recordings!). */
    fun decodeFile(wavFile: File, options: SpeechOptions, job: Long = 0): Heard {
        return Heard(null)
    }
    /** Stops [job]'s decode, from any thread, if it is running. */
    fun abort(job: Long) {}
    /** [job]'s decode times for Diagnostics, once it has run; null for another or none. */
    fun spent(job: Long): SpeechModel.Spent? = null
    /** Compatibility hook for Diagnostics telemetry. */
    fun timed(times: DictationTimes, options: SpeechOptions) {}
}

internal const val LOW_MEMORY_NOTE = "Low on memory: kept single TinyASR pack resident."

internal class LocalSpeech(private val app: Context) : Recognizer {
    override fun prepare(options: SpeechOptions): Boolean = SpeechModel.prepare(app, options)

    override fun decode(pcm: ShortArray, count: Int, options: SpeechOptions, job: Long): Heard {
        val cancelFlag = SpeechModel.beginJob(job)
        val startedAt = System.nanoTime()
        val cpuStart = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(-1L)
        val prefs = SpeechPreferences(app)
        val autoMulti = options.candidates.size > 1 || (prefs.listenForLanguage && prefs.language == null)
        val requested = if (autoMulti) null else options.spoken.code
        val preferred = (options.languages.map { it.code } + listOf("en", "hi", "ml")).distinct()
        val res = try {
            TinyAsrEngine.transcribePcm16(
                context = app,
                pcm = pcm,
                count = count,
                requestedLanguage = requested,
                preferredLangs = preferred,
                contextHints = options.recognitionHints,
                beam = 2,
                cancelled = cancelFlag
            )
        } finally {
            SpeechModel.endJob(job)
        }
        val endedAt = System.nanoTime()
        val cpuEnd = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(-1L)
        val cpuMs = if (cpuStart >= 0 && cpuEnd >= 0) cpuEnd - cpuStart else -1L
        SpeechModel.recordSpent(
            SpeechModel.Spent(
                job = job,
                startedAt = startedAt,
                endedAt = endedAt,
                cpuMs = cpuMs,
                timings = null,
                loaded = false,
                ran = RanOn.Standard,
                threads = TinyAsrEngine.threadCount,
                choice = res?.detectedLanguage?.let { lang ->
                    val matched = DictationLanguage.matching(lang)
                    val idx = if (matched != null) options.candidates.indexOf(matched) else -1
                    if (idx >= 0) LanguageChoice(options.candidates, idx, null) else null
                }
            )
        )
        if (res == null) return Heard(null)
        return Heard(
            text = res.text,
            note = null,
            spoken = res.detectedLanguage?.let { DictationLanguage.matching(it) },
            wordsJson = res.wordsJson,
            packId = res.packId,
            detectedLanguage = res.detectedLanguage,
            confidence = res.confidence,
            decodeMs = res.decodeMs,
            wordCount = res.wordCount
        )
    }

    override fun decodeFile(wavFile: File, options: SpeechOptions, job: Long): Heard {
        val cancelFlag = SpeechModel.beginJob(job)
        val startedAt = System.nanoTime()
        val cpuStart = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(-1L)
        val prefs = SpeechPreferences(app)
        val autoMulti = options.candidates.size > 1 || (prefs.listenForLanguage && prefs.language == null)
        val requested = if (autoMulti) null else options.spoken.code
        val preferred = (options.languages.map { it.code } + listOf("en", "hi", "ml")).distinct()
        val res = try {
            TinyAsrEngine.transcribeWavFile(
                context = app,
                wavFile = wavFile,
                requestedLanguage = requested,
                preferredLangs = preferred,
                contextHints = options.recognitionHints,
                beam = 2,
                cancelled = cancelFlag
            )
        } finally {
            SpeechModel.endJob(job)
        }
        val endedAt = System.nanoTime()
        val cpuEnd = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(-1L)
        val cpuMs = if (cpuStart >= 0 && cpuEnd >= 0) cpuEnd - cpuStart else -1L
        SpeechModel.recordSpent(
            SpeechModel.Spent(
                job = job,
                startedAt = startedAt,
                endedAt = endedAt,
                cpuMs = cpuMs,
                timings = null,
                loaded = false,
                ran = RanOn.Standard,
                threads = TinyAsrEngine.threadCount,
                choice = res?.detectedLanguage?.let { lang ->
                    val matched = DictationLanguage.matching(lang)
                    val idx = if (matched != null) options.candidates.indexOf(matched) else -1
                    if (idx >= 0) LanguageChoice(options.candidates, idx, null) else null
                }
            )
        )
        if (res == null) return Heard(null)
        return Heard(
            text = res.text,
            note = null,
            spoken = res.detectedLanguage?.let { DictationLanguage.matching(it) },
            wordsJson = res.wordsJson,
            packId = res.packId,
            detectedLanguage = res.detectedLanguage,
            confidence = res.confidence,
            decodeMs = res.decodeMs,
            wordCount = res.wordCount
        )
    }

    override fun abort(job: Long) = SpeechModel.abort(job)
    override fun spent(job: Long) = SpeechModel.spent(job)
}

internal object SpeechModel {
    @Volatile var capacityOverride: List<Int?>? = null
    private val activeJobs = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicBoolean>()

    fun beginJob(job: Long): java.util.concurrent.atomic.AtomicBoolean =
        java.util.concurrent.atomic.AtomicBoolean(false).also { activeJobs[job] = it }

    fun endJob(job: Long) { activeJobs.remove(job) }

    private val capacities: List<Int?> by lazy {
        capacityOverride ?: (0 until Runtime.getRuntime().availableProcessors()).map {
            runCatching { File("/sys/devices/system/cpu/cpu$it/cpu_capacity").readText().trim().toInt() }.getOrNull()
        }
    }

    internal val threads: Int by lazy {
        val rated = capacities.filterNotNull()
        val fast = if (rated.size == capacities.size && rated.max() > 0) rated.count { it * 10 >= rated.max() * 6 } else capacities.size
        fast.coerceIn(1, 4)
    }

    internal val poolMask: Long by lazy { fastCoreMask(capacities) }
    val debugRatings: List<Int?>? get() = capacityOverride

    class Spent(
        val job: Long,
        val startedAt: Long,
        val endedAt: Long,
        val cpuMs: Long,
        val timings: LongArray?,
        val loaded: Boolean,
        val ran: RanOn = RanOn.Standard,
        val threads: Int = 0,
        val choice: LanguageChoice? = null
    )

    @Volatile private var lastSpent: Spent? = null
    fun recordSpent(s: Spent) { lastSpent = s }
    fun spent(job: Long) = lastSpent?.takeIf { it.job == job }

    fun prepare(app: Context, options: SpeechOptions): Boolean {
        val before = TinyAsrEngine.activePackId
        val (packId, _) = TinyAsrEngine.resolveInstalledTarget(app, options.spoken.code)
        val handle = TinyAsrEngine.ensurePackLoaded(app, packId)
        if (options.candidates.size > 1) TinyAsrEngine.ensureLidLoaded(app)
        return handle != 0L && before != packId
    }

    fun prepare(app: Context, engine: Engine): Boolean {
        val before = TinyAsrEngine.activePackId
        val handle = TinyAsrEngine.ensurePackLoaded(app, "en-es-it-pt")
        return handle != 0L && before != "en-es-it-pt"
    }

    fun dictationCores(): Long = poolMask

    class Measured(val downloaded: Boolean, val wallMs: Long, val cpuMs: Long, val timings: LongArray, val text: String)

    fun measure(app: Context, pcm: ShortArray, threads: Int, pool: Int, mask: Long, job: Long): Measured? {
        val cpu = runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(0L)
        val started = System.nanoTime()
        val res = TinyAsrEngine.transcribePcm16(app, pcm, pcm.size, "en") ?: return null
        val wall = (System.nanoTime() - started) / 1_000_000L
        val cpuDelta = (runCatching { android.os.Process.getElapsedCpuTime() }.getOrDefault(cpu) - cpu).coerceAtLeast(0L)
        return Measured(true, wall, cpuDelta, longArrayOf(wall * 1000L), res.text)
    }

    fun measureEnglish(app: Context, pcm: ShortArray, job: Long): Measured? = measure(app, pcm, threads, threads, poolMask, job)

    fun abort(job: Long) { activeJobs[job]?.set(true) }
    fun releaseSoon() { TinyAsrEngine.releaseSoon() }
}

internal fun fastCoreMask(capacities: List<Int?>): Long {
    if (capacities.isEmpty() || capacities.size > 64) return 0
    val rated = capacities.map { it ?: return 0 }
    val top = rated.max()
    if (top <= 0) return 0
    val fast = rated.withIndex().filter { (_, capacity) -> capacity * 2 >= top }
    if (fast.size == rated.size) return 0
    return fast.fold(0L) { mask, (core, _) -> mask or (1L shl core) }
}

/** Compatibility shim for Diagnostics library label lookup — points to `libhextinyasr.so` + `libhexblood.so`. */
internal object Whisper {
    fun library(): String? = TinyAsrNative.nativeLibraryPath()
}
