package ly.anoma.hex.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import ly.anoma.hex.recordings.DurableWavWriter
import ly.anoma.hex.recordings.RecordingEntry
import ly.anoma.hex.recordings.RecordingStore
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

internal enum class SpeechPhase { Idle, Opening, Listening, Transcribing }

private const val LOG_TAG = "BloodHexSpeech"

internal const val SPEECH_LEAD_MS = 300
internal const val SPEECH_TAIL_MS = 500

internal fun speechSpan(first: Int, last: Int, count: Int, rate: Int = 16_000): IntRange =
    if (first < 0) 0 until count
    else maxOf(0, first - rate * SPEECH_LEAD_MS / 1000) until minOf(count, last + rate * SPEECH_TAIL_MS / 1000)

internal const val SPEECH_GAP_MS = 300
internal const val SPEECH_MIN_MS = 120

internal class SpeechEdges(private val rate: Int = 16_000) {
    var first = -1
        private set
    var last = 0
        private set
    private var start = -1
    private var end = 0
    private var voice = 0
    fun block(at: Int, n: Int, voiced: Boolean) {
        if (!voiced) return
        if (start < 0 || at - end > rate * SPEECH_GAP_MS / 1000) { start = at; voice = 0 }
        voice += n; end = at + n
        if (voice >= rate * SPEECH_MIN_MS / 1000) { if (first < 0) first = start; last = end }
    }
}

internal class SpeechEnd(private val quietMs: Int, private val waitMs: Int, private val rate: Int = 16_000) {
    fun reached(edges: SpeechEdges, count: Int) =
        if (edges.first < 0) count >= rate.toLong() * waitMs / 1000
        else count - edges.last >= rate.toLong() * quietMs / 1000
}

internal const val SILENCED_MS = 1000
internal const val MIC_MUTED_NOTE = "The phone muted the microphone"

internal class Silenced(private val rate: Int = 16_000) {
    private var zeros = 0
    private var live = false
    fun block(pcm: ShortArray, from: Int, to: Int): Boolean {
        if (live) return false
        for (i in from until to) if (pcm[i].toInt() != 0) { live = true; return false }
        zeros += to - from
        return zeros >= rate * SILENCED_MS / 1000
    }
}

private val jobs = AtomicLong()

internal enum class DictationPlace { Keyboard, Home, QuickSettings, SpeechRequest, Recognizer }
internal enum class ModelAtTick { Loaded, LoadedWhileSpeaking, Loading, LoadedAfter, Unknown }

internal fun modelAtTick(tick: Long, prepared: Long, prepareLoaded: Boolean, decodeLoaded: Boolean) = when {
    decodeLoaded -> ModelAtTick.LoadedAfter
    prepared == 0L -> ModelAtTick.Unknown
    prepareLoaded && tick != 0L && prepared > tick -> ModelAtTick.Loading
    prepareLoaded -> ModelAtTick.LoadedWhileSpeaking
    else -> ModelAtTick.Loaded
}

internal class DictationTimes(
    val place: DictationPlace, val recordedMs: Long, val keptMs: Long, val model: ModelAtTick,
    val modelReadyMs: Long, val tick: Boolean, val stoppedMs: Long, val decodeStartedMs: Long,
    val decodeEndedMs: Long, val insertedMs: Long?, val cpuMs: Long, val timings: LongArray?,
    val ran: RanOn = RanOn.Standard, val threads: Int = 0, val choice: LanguageChoice? = null
)

internal val lastDictation = MutableStateFlow<DictationTimes?>(null)

internal data class LiveDictationUpdate(
    val elapsedMs: Long,
    val previewText: String,
    val committedText: String,
    val wordCount: Int,
    val languageLabel: String
)

/**
 * Unlimited-duration, crash-proof, live-streaming microphone capture powered by Telegram's TinyASR
 * and our Blood durable WAV engine (`DurableWavWriter` + `RecordingStore`).
 *
 * - NO 1-minute limit: streams 16 kHz PCM continuously to disk (supports 60+ minute dictations!)
 *   with 1-second fsync checkpoints so OS kills / interruptions never lose recorded audio.
 * - Real-time streaming captions: feeds 200ms chunks into `TinyAsrEngine.LiveSession` on a dedicated
 *   worker thread while recording, emitting live words + elapsed clock to the keyboard & app UI.
 * - Full-context finish pass: uses `tinyasr_file_*` (bounded 2-3 MiB sliding-window RAM!) with
 *   TinyPar automatic paragraphs + word timestamps, and saves every dictation to `RecordingStore`
 *   (Wispr Flow-style history with timestamps, audio playback, and 1-tap sharing).
 */
internal class MicCapture(
    private val context: Context,
    private val recognizer: Recognizer,
    private val place: DictationPlace,
    private val update: (SpeechPhase, String?) -> Unit,
    private val meter: (Float) -> Unit,
    private val insert: (String, String, SpeechOptions, Int) -> Unit,
    private val speaking: () -> Unit = {},
    private val liveUpdate: (LiveDictationUpdate) -> Unit = {},
    private val onSaved: (RecordingEntry) -> Unit = {}
) {
    private class Ticket(val options: SpeechOptions, val field: Int, val end: SpeechEnd?, val audio: Context?) {
        val job = jobs.incrementAndGet()
        val recordingId = RecordingStore.newRecordingId()
        val startedWallMs = System.currentTimeMillis()
        @Volatile var finish = false
        @Volatile var cancelled = false
        @Volatile var paused = false
        var left = false
        var done = false
        var note: String? = null
        var text: String? = null
        var heard: String? = null
        var written: SpeechOptions? = null
        @Volatile var tickAt = 0L
        @Volatile var preparedAt = 0L
        @Volatile var prepareLoaded = false
        @Volatile var stoppedAt = 0L
        @Volatile var recordedSamples = 0L
        @Volatile var keptSamples = 0L
        var spent: SpeechModel.Spent? = null
        var sounds = false
        var guardMs = 0L
        @Volatile var startPending = false
        @Volatile var muteEndsAt = 0L
        @Volatile var startSounded = false
        var stopSoundAt = 0L
        var failed = false
        var wavFile: File? = null
        @Volatile var fgsStarted = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val recorder = Executors.newSingleThreadExecutor { Thread(it, "BloodHex Mic") }
    private val transcriber = Executors.newSingleThreadExecutor { Thread(it, "BloodHex TinyASR") }
    private var active: Ticket? = null
    private val queue = ArrayDeque<Ticket>()
    @Volatile private var decoding: Ticket? = null
    var phase = SpeechPhase.Idle
        private set
    val canStart get() = active == null
    val isPaused get() = active?.paused == true

    fun togglePause(): Boolean {
        val t = active ?: return false
        t.paused = !t.paused
        return t.paused
    }

    fun start(options: SpeechOptions, field: Int = 0, end: SpeechEnd? = null, audio: Context? = null) {
        if (active != null) return
        val ticket = Ticket(options, field, end, audio)
        DictationSounds.prepare(context)?.let { ticket.sounds = true; ticket.guardMs = it; ticket.startPending = true }
        active = ticket
        publish(SpeechPhase.Opening)
        // Start foreground mic service immediately while app/IME is in foreground (Android 14-16 safe!)
        if (place != DictationPlace.Recognizer) {
            ticket.fgsStarted = true
            DictationForegroundService.start(context, options.spoken.label, "Recording durably offline")
        }
        transcriber.execute {
            try {
                if (!ticket.cancelled) {
                    ticket.prepareLoaded = recognizer.prepare(ticket.options)
                    ticket.preparedAt = System.nanoTime()
                }
            } catch (_: Throwable) {}
        }
        recorder.execute {
            try {
                record(ticket)
            } catch (_: SecurityException) {
                if (ticket.fgsStarted) DictationForegroundService.stop(context)
                complete(ticket, "Allow the microphone in Hex", failed = true)
            } catch (_: Exception) {
                if (ticket.fgsStarted) DictationForegroundService.stop(context)
                complete(ticket, "Microphone unavailable. Try again.", failed = true)
            }
        }
    }

    fun finish() {
        val ticket = active ?: return
        if (ticket.tickAt == 0L) ticket.tickAt = System.nanoTime()
        ticket.finish = true
        publish(SpeechPhase.Transcribing)
    }

    fun cancelLatest() {
        val ticket = active
        if (ticket != null) {
            if (ticket.sounds && ticket.startSounded) DictationSounds.play(SoundCue.Cancel)
            ticket.cancelled = true
            active = null
            if (ticket.fgsStarted) DictationForegroundService.stop(context)
            publish(current())
        } else cancel(sound = true)
    }

    fun leave() {
        queue.forEach { it.left = true }
        active?.let { it.left = true; finish() }
    }

    fun cancel(sound: Boolean = false) {
        val discarded = active?.takeIf { it.startSounded } ?: queue.firstOrNull()
        if (sound && discarded?.sounds == true) DictationSounds.play(SoundCue.Cancel)
        active?.let {
            it.cancelled = true
            if (it.fgsStarted) DictationForegroundService.stop(context)
        }
        active = null
        queue.forEach { it.cancelled = true }
        queue.clear()
        decoding?.takeIf { it.cancelled }?.let { recognizer.abort(it.job) }
        publish(SpeechPhase.Idle)
    }

    fun close() {
        cancel()
        recorder.shutdownNow()
        transcriber.shutdownNow()
    }

    private fun current() = when {
        active != null -> phase.takeIf { it == SpeechPhase.Opening || it == SpeechPhase.Listening } ?: SpeechPhase.Listening
        queue.isNotEmpty() -> SpeechPhase.Transcribing
        else -> SpeechPhase.Idle
    }

    private fun publish(value: SpeechPhase, note: String? = null) {
        phase = value
        update(value, note)
    }

    private fun complete(
        ticket: Ticket, note: String? = null, text: String? = null, heard: String? = null,
        written: SpeechOptions? = null, failed: Boolean = false
    ) = main.post {
        if (active === ticket) active = null
        if (ticket.cancelled) { publish(current()); return@post }
        ticket.done = true; ticket.note = note; ticket.text = text; ticket.heard = heard
        ticket.written = written; ticket.failed = failed
        if (ticket !in queue) queue.addLast(ticket)
        var shown: String? = null
        while (queue.firstOrNull()?.done == true) {
            val next = queue.removeFirst()
            if (!next.left) shown = next.note ?: shown
            next.text?.let { insert(it, next.heard ?: it, next.written ?: next.options, next.field) }
            sound(next)
            next.spent?.let {
                val times = durations(next, it, if (next.text != null) System.nanoTime() else 0L)
                lastDictation.value = times
                try { recognizer.timed(times, next.options) } catch (_: Exception) {}
            }
        }
        publish(current(), shown)
    }

    private fun sound(ticket: Ticket) {
        if (!ticket.sounds || active != null) return
        when {
            ticket.failed -> DictationSounds.play(SoundCue.Error)
            ticket.text != null && ticket.stopSoundAt != 0L &&
                SystemClock.uptimeMillis() - ticket.stopSoundAt >= DONE_AFTER_STOP_MS -> DictationSounds.play(SoundCue.Done)
        }
    }

    private fun startPlayed(ticket: Ticket, at: Long?) {
        if (at != null) { ticket.muteEndsAt = at + ticket.guardMs; ticket.startSounded = true }
        ticket.startPending = false
    }

    private fun durations(ticket: Ticket, spent: SpeechModel.Spent, inserted: Long): DictationTimes {
        val base = if (ticket.tickAt != 0L) ticket.tickAt else ticket.stoppedAt
        fun ms(at: Long) = (at - base) / 1_000_000
        return DictationTimes(
            place, ticket.recordedSamples * 1000L / 16_000L, ticket.keptSamples * 1000L / 16_000L,
            modelAtTick(ticket.tickAt, ticket.preparedAt, ticket.prepareLoaded, spent.loaded),
            if (ticket.preparedAt != 0L) ms(ticket.preparedAt) else 0,
            ticket.tickAt != 0L, ms(ticket.stoppedAt), ms(spent.startedAt), ms(spent.endedAt),
            if (inserted != 0L) ms(inserted) else null, spent.cpuMs, spent.timings, spent.ran, spent.threads, spent.choice
        )
    }

    private fun transcribeDurableFile(ticket: Ticket, wavFile: File, saveRecording: Boolean) = main.post {
        if (active === ticket) active = null
        if (ticket.cancelled) {
            if (ticket.fgsStarted) DictationForegroundService.stop(context)
            if (!saveRecording || wavFile.length() < 44L + 32_000L) {
                RecordingStore.delete(context, ticket.recordingId)
            } else {
                markInterrupted(ticket, wavFile)
            }
            publish(current())
            return@post
        }
        queue.addLast(ticket)
        publish(current())
        transcriber.execute {
            decoding = ticket
            try {
                if (ticket.cancelled) {
                    if (saveRecording && wavFile.length() >= 44L + 32_000L) markInterrupted(ticket, wavFile)
                    else RecordingStore.delete(context, ticket.recordingId)
                    return@execute
                }
                val heard = recognizer.decodeFile(wavFile, ticket.options, ticket.job)
                ticket.spent = recognizer.spent(ticket.job)
                if (ticket.cancelled) {
                    if (saveRecording && wavFile.length() >= 44L + 32_000L) markInterrupted(ticket, wavFile)
                    else RecordingStore.delete(context, ticket.recordingId)
                    return@execute
                }
                val options = heard.spoken?.let(ticket.options::writtenIn) ?: ticket.options
                val formatted = heard.text?.let { SpokenText.format(it, options) }
                val durMs = ticket.recordedSamples * 1000L / 16_000L
                val finalText = formatted?.trim().orEmpty()
                if (saveRecording) {
                    val entry = RecordingEntry(
                        id = ticket.recordingId,
                        createdAtMs = ticket.startedWallMs,
                        durationMs = durMs,
                        language = heard.detectedLanguage ?: options.spoken.code,
                        detectedLanguage = heard.detectedLanguage,
                        confidence = heard.confidence,
                        packId = heard.packId,
                        audioPath = wavFile.absolutePath,
                        audioBytes = wavFile.length(),
                        transcript = finalText,
                        wordsJson = heard.wordsJson,
                        targetApp = ticket.options.targetApp.ifEmpty { place.name },
                        status = if (formatted == null) "interrupted" else "completed",
                        decodeMs = heard.decodeMs,
                        wordCount = if (heard.wordCount > 0) heard.wordCount
                            else finalText.split(Regex("\\s+")).count { it.isNotEmpty() }
                    )
                    RecordingStore.upsert(context, entry)
                    main.post { onSaved(entry) }
                } else {
                    RecordingStore.delete(context, ticket.recordingId)
                }
                when (formatted) {
                    null -> complete(ticket, "Couldn’t transcribe. Audio saved in Recordings.", failed = true)
                    "" -> complete(ticket, "No speech heard")
                    else -> complete(ticket, heard.note, formatted, heard.text, options)
                }
            } catch (_: UnsatisfiedLinkError) {
                if (saveRecording) markInterrupted(ticket, wavFile)
                complete(ticket, "Speech model unavailable", failed = true)
            } catch (_: Exception) {
                if (saveRecording) markInterrupted(ticket, wavFile)
                complete(ticket, "Couldn’t transcribe. Audio saved in Recordings.", failed = true)
            } finally {
                decoding = null
                if (ticket.fgsStarted && active == null) DictationForegroundService.stop(context)
            }
        }
    }

    private fun markInterrupted(ticket: Ticket, wavFile: File) {
        if (!wavFile.isFile || wavFile.length() <= 44L) {
            RecordingStore.delete(context, ticket.recordingId)
            return
        }
        val durMs = ((wavFile.length() - 44L).coerceAtLeast(0L) * 1000L) / 32_000L
        RecordingStore.upsert(
            context,
            RecordingEntry(
                id = ticket.recordingId,
                createdAtMs = ticket.startedWallMs,
                durationMs = durMs,
                language = ticket.options.spoken.code,
                packId = ticket.options.spoken.packId,
                audioPath = wavFile.absolutePath,
                audioBytes = wavFile.length(),
                transcript = "",
                targetApp = ticket.options.targetApp.ifEmpty { place.name },
                status = "interrupted"
            )
        )
    }

    @SuppressLint("MissingPermission")
    private fun record(ticket: Ticket) {
        if (ticket.cancelled) return
        val rate = 16_000
        val block = rate / 25 // 40 ms = 640 samples
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuffer > 0)
        val audioManager = context.getSystemService(AudioManager::class.java)
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener {}
            .build()
        var hasFocus = false
        var routedBt = false
        val record = AudioRecord.Builder()
            .apply { ticket.audio?.let { setContext(it) } }
            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
            )
            // 6-second hardware ring buffer so UFS fsync checkpoints never overflow AudioRecord!
            .setBufferSizeInBytes(maxOf(minBuffer, rate * 12))
            .build()

        val saveRecording = SpeechPreferences(context).saveRecordings
        val recDir = RecordingStore.recordingsDir(context)
        val wavFile = RecordingStore.wavFileFor(recDir, ticket.recordingId)
        ticket.wavFile = wavFile

        // Mark ID active so RecordingStore.refresh() never repairs/truncates an in-flight WAV!
        RecordingStore.markRecordingActive(ticket.recordingId)
        if (saveRecording) {
            RecordingStore.upsert(
                context,
                RecordingEntry(
                    id = ticket.recordingId,
                    createdAtMs = ticket.startedWallMs,
                    durationMs = 0L,
                    language = ticket.options.spoken.code,
                    packId = ticket.options.spoken.packId,
                    audioPath = wavFile.absolutePath,
                    audioBytes = 44L,
                    transcript = "",
                    targetApp = ticket.options.targetApp.ifEmpty { place.name },
                    status = "recording"
                )
            )
        }

        val speechPrefs = SpeechPreferences(context)
        val autoLid = speechPrefs.listenForLanguage && speechPrefs.language == null
        val preferredLangs = (ticket.options.languages.map { it.code } + listOf("en", "hi", "ml")).distinct()
        val finishSentinel = ShortArray(0)
        val badgeLabelInit = if (autoLid || ticket.options.candidates.size > 1) "AUTO" else ticket.options.spoken.code.uppercase()
        val badgeLabel = java.util.concurrent.atomic.AtomicReference(badgeLabelInit)
        val streamQueue = LinkedBlockingQueue<ShortArray>(256) // ~51s buffer
        val liveDropped = java.util.concurrent.atomic.AtomicBoolean(false)
        val liveResult = java.util.concurrent.atomic.AtomicReference<TinyAsrDecodeResult?>(null)
        val liveDetectedLang = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val liveConfidence = java.util.concurrent.atomic.AtomicReference(0f)
        val liveActive = TinyAsrNative.loaded && place != DictationPlace.Recognizer

        val streamThread = if (liveActive) Thread({
            var session: TinyAsrEngine.LiveSession? = null
            var lidRan = !autoLid
            val lidChunks = if (autoLid) ArrayList<ShortArray>(16) else null
            var lidSamples = 0
            var curLang = ticket.options.spoken.code
            try {
                TinyAsrNative.nativePinBigCores()
                session = TinyAsrEngine.openLiveSession(
                    context = context,
                    languageCode = curLang,
                    contextHints = ticket.options.recognitionHints,
                    beam = 2,
                    lowCpu = false
                )
                while (!ticket.cancelled && !Thread.currentThread().isInterrupted) {
                    val chunk = streamQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    if (chunk === finishSentinel) {
                        if (session != null && !liveDropped.get()) {
                            liveResult.set(session.finishToResult(liveDetectedLang.get(), liveConfidence.get(), if (ticket.tickAt != 0L) ticket.tickAt else System.nanoTime()))
                        }
                        break
                    }
                    // Background live TinyLID: once ~2.5s of speech is collected, detect EN/HI/ML once (~25-40ms)
                    if (!lidRan && lidChunks != null) {
                        lidChunks.add(chunk)
                        lidSamples += chunk.size
                        if (lidSamples >= 40_000) {
                            lidRan = true
                            val buf = ShortArray(lidSamples)
                            var pos = 0
                            for (c in lidChunks) { c.copyInto(buf, pos); pos += c.size }
                            val det = TinyAsrEngine.detectLanguage(context, buf, buf.size, preferredLangs)
                            if (det != null) {
                                liveDetectedLang.set(det.first)
                                liveConfidence.set(det.second)
                                val (targetPack, targetLang) = TinyAsrEngine.resolveInstalledTarget(context, det.first)
                                if (det.second >= 0.55f && (targetLang != curLang || targetPack != session?.packId)) {
                                    session?.close()
                                    curLang = targetLang
                                    badgeLabel.set(targetLang.uppercase())
                                    session = TinyAsrEngine.openLiveSession(
                                        context = context,
                                        languageCode = targetLang,
                                        contextHints = ticket.options.recognitionHints,
                                        beam = 2,
                                        lowCpu = false
                                    )
                                    // Replay buffered 2.5s immediately into the detected language session
                                    for (c in lidChunks) {
                                        session?.push(c, 0, c.size)
                                    }
                                    lidChunks.clear()
                                    val snapText = session?.lastPreviewText.orEmpty()
                                    val elapsedMs = ticket.recordedSamples * 1000L / rate
                                    val lbl = badgeLabel.get()
                                    main.post {
                                        if (active === ticket && phase == SpeechPhase.Listening) {
                                            liveUpdate(LiveDictationUpdate(elapsedMs, snapText, "", 0, lbl))
                                        }
                                    }
                                    continue
                                } else {
                                    badgeLabel.set(targetLang.uppercase())
                                }
                            }
                            lidChunks.clear()
                        }
                    }
                    val snap = session?.push(chunk, 0, chunk.size) ?: continue
                    val elapsedMs = ticket.recordedSamples * 1000L / rate
                    val lbl = badgeLabel.get()
                    main.post {
                        if (active === ticket && phase == SpeechPhase.Listening) {
                            liveUpdate(LiveDictationUpdate(elapsedMs, snap.fullText, snap.committedText, snap.wordCount, lbl))
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // Clean abort on cancel/error
            } catch (_: Throwable) {
                liveResult.set(null)
            } finally {
                session?.close()
            }
        }, "BloodHex LiveStream").apply { isDaemon = true; start() } else null

        var totalSamples = 0L
        var voicedSamples = 0L
        val edges = SpeechEdges(rate)
        var lastMeterMs = 0L
        var lastTimerMs = 0L
        var recordingStarted = 0L
        val silence = Silenced(rate)
        var silenced = false
        var spoke = false
        val readBuf = ShortArray(block)
        val streamAccum = ShortArray(rate / 5) // 200ms = 3200 samples
        var accumLen = 0
        var shouldDrainLive = false

        try {
            DurableWavWriter(wavFile).use { wavWriter ->
                check(record.state == AudioRecord.STATE_INITIALIZED)
                if (!ticket.cancelled && !ticket.finish) {
                    hasFocus = runCatching {
                        audioManager?.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    }.getOrDefault(false)
                    val btComm = runCatching {
                        audioManager?.availableCommunicationDevices?.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        }
                    }.getOrNull()
                    if (btComm != null) {
                        routedBt = runCatching { audioManager?.setCommunicationDevice(btComm) == true }.getOrDefault(false)
                        runCatching {
                            audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull {
                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            }?.let(record::setPreferredDevice)
                        }
                    }
                    record.startRecording()
                    recordingStarted = SystemClock.uptimeMillis()
                    check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                    main.post {
                        if (active === ticket && !ticket.finish) {
                            publish(SpeechPhase.Listening)
                            if (ticket.sounds) DictationSounds.play(
                                SoundCue.Start,
                                wanted = { active === ticket && !ticket.finish && !ticket.cancelled }
                            ) { at -> startPlayed(ticket, at) }
                        } else ticket.startPending = false
                    }
                }
                var emptyReads = 0
                while (!ticket.finish && !ticket.cancelled && !silenced) {
                    val n = record.read(readBuf, 0, block, AudioRecord.READ_BLOCKING)
                    if (n == 0) {
                        if (++emptyReads <= 10) continue
                        if (totalSamples > 0) break
                        error("AudioRecord returned 0")
                    }
                    if (n < 0) {
                        if (totalSamples > 0) break
                        error("AudioRecord read error: $n")
                    }
                    emptyReads = 0
                    if (ticket.paused) continue

                    val muted = startMuteSamples(ticket.startPending, ticket.muteEndsAt, recordingStarted, rate)
                    val curInt = totalSamples.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    if (curInt < muted) {
                        val zeroCount = minOf(n, muted - curInt)
                        readBuf.fill(0, 0, zeroCount)
                    }
                    if (curInt >= muted && silence.block(readBuf, 0, n)) silenced = true

                    var energy = 0.0
                    for (i in 0 until n) energy += readBuf[i].toDouble() * readBuf[i]
                    val rms = sqrt(energy / n) / 32768.0
                    if (rms > .004) voicedSamples += n
                    if (totalSamples < Int.MAX_VALUE - n) {
                        edges.block(totalSamples.toInt(), n, rms > .004)
                    }

                    wavWriter.appendPcm16(readBuf, 0, n)
                    totalSamples += n
                    ticket.recordedSamples = totalSamples

                    if (liveActive) {
                        var srcOff = 0
                        while (srcOff < n) {
                            val take = minOf(n - srcOff, streamAccum.size - accumLen)
                            readBuf.copyInto(streamAccum, accumLen, srcOff, srcOff + take)
                            accumLen += take
                            srcOff += take
                            if (accumLen == streamAccum.size) {
                                if (!streamQueue.offer(streamAccum.copyOf())) {
                                    liveDropped.set(true)
                                }
                                accumLen = 0
                            }
                        }
                    }

                    val end = ticket.end
                    if (end != null) {
                        if (!spoke && edges.first >= 0) {
                            spoke = true
                            main.post { if (active === ticket && !ticket.cancelled) speaking() }
                        }
                        if (end.reached(edges, totalSamples.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())) {
                            if (ticket.tickAt == 0L) ticket.tickAt = System.nanoTime()
                            break
                        }
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastMeterMs >= 75) {
                        lastMeterMs = now
                        main.post { if (active === ticket && phase == SpeechPhase.Listening) meter(rms.toFloat()) }
                    }
                    if (now - lastTimerMs >= 500) {
                        lastTimerMs = now
                        val elapsedMs = totalSamples * 1000L / rate
                        val lbl = badgeLabel.get()
                        main.post {
                            if (active === ticket && phase == SpeechPhase.Listening) {
                                liveUpdate(LiveDictationUpdate(elapsedMs, "", "", 0, lbl))
                            }
                        }
                    }
                }
                shouldDrainLive = liveActive && !ticket.cancelled && !silenced && !liveDropped.get() &&
                    voicedSamples >= rate / 10 && totalSamples >= rate / 4
            }
        } catch (e: Exception) {
            if (saveRecording && totalSamples >= rate) markInterrupted(ticket, wavFile)
            throw e
        } finally {
            RecordingStore.markRecordingInactive(ticket.recordingId)
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            } finally {
                try { record.release() } finally {
                    if (routedBt) runCatching { audioManager?.clearCommunicationDevice() }
                    if (hasFocus) runCatching { audioManager?.abandonAudioFocusRequest(focusRequest) }
                }
            }
            if (streamThread != null) {
                if (shouldDrainLive) {
                    if (accumLen > 0) {
                        if (!streamQueue.offer(streamAccum.copyOf(accumLen))) liveDropped.set(true)
                        accumLen = 0
                    }
                    if (!liveDropped.get() && streamQueue.offer(finishSentinel)) {
                        runCatching { streamThread.join(10_000) }
                        if (streamThread.isAlive) {
                            streamThread.interrupt()
                            runCatching { streamThread.join(1000) }
                        }
                    } else {
                        streamThread.interrupt()
                        runCatching { streamThread.join(2000) }
                    }
                } else {
                    streamThread.interrupt()
                    runCatching { streamThread.join(2000) }
                }
            }
        }

        ticket.stoppedAt = System.nanoTime()
        if (ticket.sounds && !ticket.cancelled) main.post {
            if (ticket.startSounded && !ticket.cancelled) {
                ticket.stopSoundAt = SystemClock.uptimeMillis()
                DictationSounds.play(SoundCue.Stop)
            }
        }
        ticket.recordedSamples = totalSamples
        ticket.keptSamples = totalSamples
        if (Log.isLoggable(LOG_TAG, Log.DEBUG)) {
            Log.d(LOG_TAG, "captured $totalSamples samples (${totalSamples / rate}s), $voicedSamples voiced")
        }
        if (ticket.cancelled) {
            if (ticket.fgsStarted) DictationForegroundService.stop(context)
            if (saveRecording && totalSamples >= rate * 3L) {
                markInterrupted(ticket, wavFile)
            } else {
                RecordingStore.delete(context, ticket.recordingId)
            }
            return
        }
        if (silenced) {
            if (ticket.fgsStarted) DictationForegroundService.stop(context)
            RecordingStore.delete(context, ticket.recordingId)
            complete(ticket, MIC_MUTED_NOTE, failed = true)
            return
        }
        if (voicedSamples < rate / 10 || totalSamples < rate / 4) {
            if (ticket.fgsStarted) DictationForegroundService.stop(context)
            RecordingStore.delete(context, ticket.recordingId)
            complete(ticket, "No speech heard")
            return
        }

        // STREAMING-FIRST FAST PATH: if LiveSession already finished with full-context text + TinyPar, skip WAV re-decode!
        val fastRes = liveResult.get()?.takeIf { !liveDropped.get() && it.text.isNotBlank() }
        if (fastRes != null) {
            val detected = fastRes.detectedLanguage?.let { DictationLanguage.matching(it) }
            val options = detected?.let(ticket.options::writtenIn) ?: ticket.options
            val formatted = SpokenText.format(fastRes.text, options).trim()
            if (formatted.isNotEmpty()) {
                val durMs = totalSamples * 1000L / rate
                ticket.spent = SpeechModel.Spent(
                    job = ticket.job,
                    startedAt = ticket.stoppedAt,
                    endedAt = System.nanoTime(),
                    cpuMs = fastRes.decodeMs,
                    timings = null,
                    loaded = false,
                    ran = RanOn.Standard,
                    threads = TinyAsrEngine.threadCount,
                    choice = detected?.let { lang ->
                        val idx = options.candidates.indexOf(lang)
                        if (idx >= 0) LanguageChoice(options.candidates, idx, null) else null
                    }
                )
                if (saveRecording) {
                    val entry = RecordingEntry(
                        id = ticket.recordingId,
                        createdAtMs = ticket.startedWallMs,
                        durationMs = durMs,
                        language = fastRes.detectedLanguage ?: options.spoken.code,
                        detectedLanguage = fastRes.detectedLanguage,
                        confidence = fastRes.confidence,
                        packId = fastRes.packId,
                        audioPath = wavFile.absolutePath,
                        audioBytes = wavFile.length(),
                        transcript = formatted,
                        wordsJson = fastRes.wordsJson,
                        targetApp = ticket.options.targetApp.ifEmpty { place.name },
                        status = "completed",
                        decodeMs = fastRes.decodeMs,
                        wordCount = if (fastRes.wordCount > 0) fastRes.wordCount
                            else formatted.split(Regex("\\s+")).count { it.isNotEmpty() }
                    )
                    RecordingStore.upsert(context, entry)
                    main.post { onSaved(entry) }
                } else {
                    RecordingStore.delete(context, ticket.recordingId)
                }
                if (ticket.fgsStarted) DictationForegroundService.stop(context)
                complete(ticket, null, formatted, fastRes.text, options)
                return
            }
        }

        // Seamless safety fallback to sliding-window full-file decode if live stream dropped or produced empty text
        transcribeDurableFile(ticket, wavFile, saveRecording)
    }
}
