package ly.anoma.hex.recordings

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ly.anoma.hex.speech.BloodCoreNative
import ly.anoma.hex.speech.TimedWord
import ly.anoma.hex.speech.TinyAsrEventParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class RecordingEntry(
    val id: String,
    val createdAtMs: Long,
    val durationMs: Long,
    val language: String,
    val detectedLanguage: String? = null,
    val confidence: Float = 0f,
    val packId: String,
    val audioPath: String,
    val audioBytes: Long,
    val transcript: String,
    val wordsJson: String = "[]",
    val targetApp: String = "",
    val status: String = "completed", // recording | completed | interrupted | recovered
    val starred: Boolean = false,
    val decodeMs: Long = 0L,
    val wordCount: Int = 0
) {
    val audioFile: File get() = File(audioPath)
    val words: List<TimedWord> get() = TinyAsrEventParser.parseWords(wordsJson)
    val rtfSpeed: Double get() = if (decodeMs > 0 && durationMs > 0) durationMs.toDouble() / decodeMs.toDouble() else 0.0

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("created_at_ms", createdAtMs)
        put("duration_ms", durationMs)
        put("language", language)
        if (detectedLanguage != null) put("detected_language", detectedLanguage)
        put("confidence", confidence.toDouble())
        put("pack_id", packId)
        put("audio_path", audioPath)
        put("audio_bytes", audioBytes)
        put("transcript", transcript)
        put("words_json", wordsJson)
        put("target_app", targetApp)
        put("status", status)
        put("starred", starred)
        put("decode_ms", decodeMs)
        put("word_count", wordCount)
    }

    fun toBloodSummaryJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("created_at_ms", createdAtMs)
        put("duration_ms", durationMs)
        put("language", language)
        put("target_app", targetApp)
        put("transcript", transcript)
        put("status", status)
        put("word_count", wordCount)
        put("audio_bytes", audioBytes)
        put("starred", starred)
    }

    companion object {
        fun fromJson(o: JSONObject): RecordingEntry? {
            val id = o.optString("id", "")
            if (id.isEmpty()) return null
            return RecordingEntry(
                id = id,
                createdAtMs = o.optLong("created_at_ms", 0L),
                durationMs = o.optLong("duration_ms", 0L),
                language = o.optString("language", "en"),
                detectedLanguage = o.optString("detected_language", "").ifEmpty { null },
                confidence = o.optDouble("confidence", 0.0).toFloat(),
                packId = o.optString("pack_id", "en-es-it-pt"),
                audioPath = o.optString("audio_path", ""),
                audioBytes = o.optLong("audio_bytes", 0L),
                transcript = o.optString("transcript", ""),
                wordsJson = o.optString("words_json", "[]"),
                targetApp = o.optString("target_app", ""),
                status = o.optString("status", "completed"),
                starred = o.optBoolean("starred", false),
                decodeMs = o.optLong("decode_ms", 0L),
                wordCount = o.optInt("word_count", 0)
            )
        }
    }
}

internal data class RecordingStats(
    val totalRecordings: Int = 0,
    val completedRecordings: Int = 0,
    val interruptedRecordings: Int = 0,
    val totalWords: Int = 0,
    val totalDurationMs: Long = 0L,
    val totalAudioBytes: Long = 0L,
    val avgWpm: Int = 0,
    val estimatedMinutesSaved: Int = 0
)

/**
 * Wispr Flow-style durable recording & transcript archive.
 *
 * Every dictation persists its audio WAV + word-timestamped JSON sidecar atomically on disk,
 * survives app kills / OS evictions, supports crash recovery, fast Blood-core full-text search,
 * SRT & timestamped TXT export, and FileProvider audio/transcript sharing.
 */
internal object RecordingStore {
    private val lock = Any()
    private val activeRecordingIds = java.util.Collections.synchronizedSet(HashSet<String>())
    private val _entries = MutableStateFlow<List<RecordingEntry>>(emptyList())
    val entries: StateFlow<List<RecordingEntry>> = _entries.asStateFlow()

    fun markRecordingActive(id: String) { activeRecordingIds.add(id) }
    fun markRecordingInactive(id: String) { activeRecordingIds.remove(id) }
    fun isRecordingActive(id: String): Boolean = activeRecordingIds.contains(id)

    fun recordingsDir(context: Context): File =
        File(context.applicationContext.filesDir, "recordings").apply { mkdirs() }

    fun recordingsDirIn(baseDir: File): File = File(baseDir, "recordings").apply { mkdirs() }

    fun newRecordingId(nowMs: Long = System.currentTimeMillis()): String =
        "rec_${nowMs}_${UUID.randomUUID().toString().take(8)}"

    fun wavFileFor(dir: File, id: String): File = File(dir, "$id.wav")
    fun metaFileFor(dir: File, id: String): File = File(dir, "$id.meta.json")

    /**
     * Loads all saved recordings newest-first and repairs any unfinalized WAV files left by a
     * prior crash or SIGKILL, marking them `"interrupted"` so the user can recover & transcribe.
     * Actively recording IDs are NEVER touched or repaired while in flight.
     */
    fun refresh(context: Context): List<RecordingEntry> = refreshIn(recordingsDir(context))

    internal fun refreshIn(dir: File): List<RecordingEntry> {
        synchronized(lock) {
            dir.mkdirs()
            val found = mutableListOf<RecordingEntry>()
            val seenIds = HashSet<String>()

            // 1. Load metadata sidecars and check for crashed `"recording"` entries
            dir.listFiles { f -> f.name.endsWith(".meta.json") }.orEmpty().forEach { metaFile ->
                val parsed = runCatching { RecordingEntry.fromJson(JSONObject(metaFile.readText())) }.getOrNull()
                    ?: return@forEach
                seenIds.add(parsed.id)
                // Never touch an actively recording WAV/metadata file!
                if (isRecordingActive(parsed.id)) {
                    found.add(parsed)
                    return@forEach
                }
                var entry = parsed
                val wav = File(entry.audioPath).takeIf { it.isFile } ?: wavFileFor(dir, entry.id)
                if (entry.status == "recording" || entry.durationMs == 0L) {
                    val repaired = if (wav.isFile) DurableWavWriter.inspectAndRepair(wav) else null
                    if (repaired == null || repaired.second < 250L) {
                        // Prune empty/0-byte crashed stub so it doesn't stick in Interrupted forever
                        if (entry.transcript.isBlank()) {
                            metaFile.delete()
                            wav.delete()
                            return@forEach
                        }
                    } else {
                        val (_, durMs) = repaired
                        entry = entry.copy(
                            audioPath = wav.absolutePath,
                            audioBytes = wav.length(),
                            durationMs = durMs,
                            status = if (entry.status == "recording") "interrupted" else entry.status
                        )
                        writeMetaAtomic(metaFile, entry)
                    }
                }
                found.add(entry)
            }

            // 2. Discover orphan WAV files that crashed before metadata was even written
            dir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().forEach { wav ->
                val id = wav.name.removeSuffix(".wav")
                if (id in seenIds || isRecordingActive(id)) return@forEach
                val repaired = DurableWavWriter.inspectAndRepair(wav) ?: return@forEach
                val (_, durMs) = repaired
                if (durMs < 250L) return@forEach
                val entry = RecordingEntry(
                    id = id,
                    createdAtMs = wav.lastModified(),
                    durationMs = durMs,
                    language = "en",
                    packId = "en-es-it-pt",
                    audioPath = wav.absolutePath,
                    audioBytes = wav.length(),
                    transcript = "",
                    status = "interrupted"
                )
                writeMetaAtomic(metaFileFor(dir, id), entry)
                found.add(entry)
            }

            val sorted = found.sortedByDescending { it.createdAtMs }
            _entries.value = sorted
            return sorted
        }
    }

    fun upsert(context: Context, entry: RecordingEntry) = upsertIn(recordingsDir(context), entry)

    internal fun upsertIn(dir: File, entry: RecordingEntry) {
        synchronized(lock) {
            dir.mkdirs()
            writeMetaAtomic(metaFileFor(dir, entry.id), entry)
            val updated = (_entries.value.filterNot { it.id == entry.id } + entry)
                .sortedByDescending { it.createdAtMs }
            _entries.value = updated
        }
    }

    fun toggleStar(context: Context, id: String) {
        val dir = recordingsDir(context)
        synchronized(lock) {
            val current = _entries.value.firstOrNull { it.id == id } ?: return
            val next = current.copy(starred = !current.starred)
            writeMetaAtomic(metaFileFor(dir, id), next)
            _entries.value = (_entries.value.filterNot { it.id == id } + next).sortedByDescending { it.createdAtMs }
        }
    }

    fun updateTranscript(context: Context, id: String, newTranscript: String) {
        val dir = recordingsDir(context)
        synchronized(lock) {
            val current = _entries.value.firstOrNull { it.id == id } ?: return
            val trimmed = newTranscript.trim()
            val wc = trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
            // Clear stale wordsJson if text was manually edited so timestamps/SRT never show old words
            val nextWords = if (trimmed == current.transcript) current.wordsJson else "[]"
            val next = current.copy(transcript = trimmed, wordCount = wc, wordsJson = nextWords)
            writeMetaAtomic(metaFileFor(dir, id), next)
            _entries.value = (_entries.value.filterNot { it.id == id } + next).sortedByDescending { it.createdAtMs }
        }
    }

    fun delete(context: Context, id: String) = deleteIn(recordingsDir(context), id)

    internal fun deleteIn(dir: File, id: String) {
        synchronized(lock) {
            metaFileFor(dir, id).delete()
            wavFileFor(dir, id).delete()
            _entries.value = _entries.value.filterNot { it.id == id }
        }
    }

    @Volatile private var cachedSummaryRef: List<RecordingEntry>? = null
    @Volatile private var cachedSummarySize: Int = -1
    @Volatile private var cachedSummaryJson: String = "[]"

    private fun summaryJsonFor(entries: List<RecordingEntry>): String {
        val ref = cachedSummaryRef
        if (ref === entries && cachedSummarySize == entries.size) return cachedSummaryJson
        val arr = JSONArray()
        entries.forEach { arr.put(it.toBloodSummaryJson()) }
        val json = arr.toString()
        cachedSummaryRef = entries
        cachedSummarySize = entries.size
        cachedSummaryJson = json
        return json
    }

    /** Searches recordings via our Blood native engine (`hex_blood_search_history`), with JVM fallback. */
    fun search(entries: List<RecordingEntry>, query: String): List<RecordingEntry> {
        val q = query.trim()
        if (q.isEmpty()) return entries
        val summary = summaryJsonFor(entries)
        val byId = entries.associateBy { it.id }
        BloodCoreNative.searchHistory(summary, q)?.let { hitsJson ->
            runCatching {
                val hits = JSONArray(hitsJson)
                return buildList(hits.length()) {
                    for (i in 0 until hits.length()) {
                        val id = hits.optJSONObject(i)?.optString("id") ?: continue
                        byId[id]?.let(::add)
                    }
                }
            }
        }
        val terms = q.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return entries.filter { e ->
            terms.all { t ->
                e.transcript.lowercase().contains(t) ||
                    e.language.lowercase().contains(t) ||
                    e.targetApp.lowercase().contains(t) ||
                    e.status.lowercase().contains(t)
            }
        }
    }

    /** Computes productivity analytics via Blood native engine (`hex_blood_compute_stats`). */
    fun stats(entries: List<RecordingEntry>): RecordingStats {
        val summary = summaryJsonFor(entries)
        BloodCoreNative.computeStats(summary)?.let { statsJson ->
            runCatching {
                val o = JSONObject(statsJson)
                return RecordingStats(
                    totalRecordings = o.optInt("total_recordings", 0),
                    completedRecordings = o.optInt("completed_recordings", 0),
                    interruptedRecordings = o.optInt("interrupted_recordings", 0),
                    totalWords = o.optInt("total_words", 0),
                    totalDurationMs = o.optLong("total_duration_ms", 0L),
                    totalAudioBytes = o.optLong("total_audio_bytes", 0L),
                    avgWpm = o.optInt("avg_wpm", 0),
                    estimatedMinutesSaved = o.optInt("estimated_minutes_saved", 0)
                )
            }
        }
        val totalWords = entries.sumOf { it.wordCount }
        val totalDur = entries.sumOf { it.durationMs }
        val avgWpm = if (totalDur >= 1000L && totalWords > 0) ((totalWords * 60_000L) / totalDur).toInt() else 0
        val typingMs = (totalWords * 60_000L) / 38L
        val savedMin = if (typingMs > totalDur) ((typingMs - totalDur) / 60_000L).toInt() else 0
        return RecordingStats(
            totalRecordings = entries.size,
            completedRecordings = entries.count { it.status == "completed" || it.status == "recovered" },
            interruptedRecordings = entries.count { it.status == "interrupted" },
            totalWords = totalWords,
            totalDurationMs = totalDur,
            totalAudioBytes = entries.sumOf { it.audioBytes },
            avgWpm = avgWpm,
            estimatedMinutesSaved = savedMin
        )
    }

    fun exportSrt(entry: RecordingEntry): String =
        BloodCoreNative.formatSrt(entry.wordsJson).ifBlank { entry.transcript }

    fun exportTimestampedTxt(entry: RecordingEntry): String =
        BloodCoreNative.formatTimestampedTxt(entry.wordsJson).ifBlank { entry.transcript }

    fun shareUriForAudio(context: Context, entry: RecordingEntry): Uri? {
        val f = entry.audioFile
        if (!f.isFile) return null
        return FileProvider.getUriForFile(context, "${context.packageName}.words", f)
    }

    fun exportTextFileUri(context: Context, fileName: String, content: String): Uri {
        val cacheDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val out = File(cacheDir, fileName)
        out.writeText(content)
        return FileProvider.getUriForFile(context, "${context.packageName}.words", out)
    }

    /**
     * Decodes any Android-supported audio file URI (ogg, opus, m4a, mp3, wav, flac, 3gp) into a
     * durable 16 kHz mono 16-bit PCM WAV in [recordingsDir] so TinyASR can transcribe it offline.
     */
    fun importAudioToWav(context: Context, uri: Uri): Pair<String, File>? {
        val id = newRecordingId()
        val dir = recordingsDir(context)
        val outFile = wavFileFor(dir, id)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    format = f
                    break
                }
            }
            if (trackIndex < 0 || format == null) return null
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                DurableWavWriter(outFile).use { writer ->
                    while (!outputDone) {
                        if (!inputDone) {
                            val inIdx = codec.dequeueInputBuffer(10_000)
                            if (inIdx >= 0) {
                                val buf = codec.getInputBuffer(inIdx)!!
                                val read = extractor.readSampleData(buf, 0)
                                if (read < 0) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, read, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                            }
                        }
                        val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val of = codec.outputFormat
                                if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            outIdx >= 0 -> {
                                if (info.size > 0) {
                                    val buf = codec.getOutputBuffer(outIdx)!!
                                    buf.position(info.offset)
                                    buf.limit(info.offset + info.size)
                                    val sbuf = buf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                    val raw = ShortArray(sbuf.remaining())
                                    sbuf.get(raw)
                                    val mono16k = downsampleToMono16k(raw, srcChannels, srcRate)
                                    writer.appendPcm16(mono16k, 0, mono16k.size)
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                            }
                        }
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            return id to outFile
        } catch (_: Exception) {
            outFile.delete()
            return null
        } finally {
            runCatching { extractor.release() }
        }
    }

    internal fun downsampleToMono16k(interleaved: ShortArray, channels: Int, sampleRate: Int): ShortArray {
        val ch = channels.coerceAtLeast(1)
        val frames = interleaved.size / ch
        if (frames == 0) return ShortArray(0)
        val mono = ShortArray(frames)
        if (ch == 1) {
            interleaved.copyInto(mono, 0, 0, frames)
        } else {
            for (i in 0 until frames) {
                var sum = 0
                for (c in 0 until ch) sum += interleaved[i * ch + c].toInt()
                mono[i] = (sum / ch).toShort()
            }
        }
        if (sampleRate == 16_000 || sampleRate <= 0) return mono
        val outLen = ((frames.toLong() * 16_000L) / sampleRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        val step = sampleRate.toDouble() / 16_000.0
        for (i in 0 until outLen) {
            val pos = i * step
            val idx = pos.toInt().coerceIn(0, frames - 1)
            val next = (idx + 1).coerceAtMost(frames - 1)
            val frac = pos - idx
            out[i] = (mono[idx] * (1.0 - frac) + mono[next] * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun writeMetaAtomic(target: File, entry: RecordingEntry) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val bytes = entry.toJson().toString(2).toByteArray(Charsets.UTF_8)
        java.io.FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
