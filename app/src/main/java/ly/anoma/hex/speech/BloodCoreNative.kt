package ly.anoma.hex.speech

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * JNI bindings to our Blood 0.0.28 native core library (`libhexblood.so`), bridged via `libhextinyasr.so`.
 *
 * On Android ARM64 devices (e.g., Galaxy S23 Ultra), every call executes natively in compiled Blood code.
 * In pure-JVM host unit tests where Android `.so` binaries are unavailable, deterministic fallback
 * helpers matching the exact Blood specification keep unit tests runnable without an emulator.
 */
internal object BloodCoreNative {
    @Volatile var loaded: Boolean = false
        private set

    init {
        loaded = TinyAsrNative.loaded
    }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativeCatalogJson(): String?
    @JvmStatic external fun nativePackForLang(lang: String): String?
    @JvmStatic external fun nativeLidCandidates(installedCsv: String, preferredCsv: String): String?
    @JvmStatic external fun nativeWavHeader(dataBytes: Long): ByteArray?
    @JvmStatic external fun nativeWavValidateHeader(header: ByteArray, fileSize: Long): LongArray?
    @JvmStatic external fun nativeMergeEvents(stateJson: String, eventsJson: String): String?
    @JvmStatic external fun nativeFormatSrt(wordsJson: String): String?
    @JvmStatic external fun nativeFormatTimestampedTxt(wordsJson: String): String?
    @JvmStatic external fun nativeSearchHistory(recordsJson: String, query: String): String?
    @JvmStatic external fun nativeComputeStats(recordsJson: String): String?

    fun version(): Int = if (loaded) runCatching { nativeVersion() }.getOrDefault(0) else 100

    fun catalogJson(): String = if (loaded) runCatching { nativeCatalogJson() }.getOrNull() ?: "[]" else "[]"

    fun packForLang(lang: String): String {
        if (loaded) {
            runCatching { nativePackForLang(lang) }.getOrNull()?.let { if (it.isNotEmpty()) return it }
        }
        return fallbackPackForLang(lang)
    }

    fun lidCandidates(installedPacks: Collection<String>, preferredLangs: Collection<String>): String {
        val instCsv = installedPacks.joinToString(",")
        val prefCsv = preferredLangs.joinToString(",")
        if (loaded) {
            runCatching { nativeLidCandidates(instCsv, prefCsv) }.getOrNull()?.let { if (it.isNotEmpty()) return it }
        }
        return fallbackLidCandidates(installedPacks, preferredLangs)
    }

    fun wavHeader(dataBytes: Long): ByteArray {
        if (loaded) {
            runCatching { nativeWavHeader(dataBytes) }.getOrNull()?.let { if (it.size == 44) return it }
        }
        return fallbackWavHeader(dataBytes)
    }

    /** Returns Pair(status: 0=invalid, 1=clean, 2=needsRepair, durationMs). */
    fun wavValidateHeader(header: ByteArray, fileSize: Long): Pair<Int, Long> {
        if (loaded) {
            runCatching { nativeWavValidateHeader(header, fileSize) }.getOrNull()?.let {
                if (it.size == 2) return it[0].toInt() to it[1]
            }
        }
        return fallbackWavValidate(header, fileSize)
    }

    fun mergeEvents(stateJson: String, eventsJson: String): String? {
        if (loaded) {
            runCatching { nativeMergeEvents(stateJson, eventsJson) }.getOrNull()?.let { return it }
        }
        return null
    }

    fun formatSrt(wordsJson: String): String {
        if (loaded) {
            runCatching { nativeFormatSrt(wordsJson) }.getOrNull()?.let { return it }
        }
        return fallbackFormatSrt(wordsJson)
    }

    fun formatTimestampedTxt(wordsJson: String): String {
        if (loaded) {
            runCatching { nativeFormatTimestampedTxt(wordsJson) }.getOrNull()?.let { return it }
        }
        return fallbackFormatTimestampedTxt(wordsJson)
    }

    fun searchHistory(recordsJson: String, query: String): String? {
        if (loaded) {
            runCatching { nativeSearchHistory(recordsJson, query) }.getOrNull()?.let { return it }
        }
        return null
    }

    fun computeStats(recordsJson: String): String? {
        if (loaded) {
            runCatching { nativeComputeStats(recordsJson) }.getOrNull()?.let { return it }
        }
        return null
    }

    // ---- Pure-JVM fallbacks mirroring blood_core/*.blood for Robolectric/JUnit host tests ----

    private fun fallbackWavHeader(dataBytes: Long): ByteArray {
        val maxData = 4294967250L
        val aligned = (dataBytes.coerceIn(0L, maxData)) and -2L
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt((aligned + 36L).toInt())
        buf.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(16_000)
        buf.putInt(32_000)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(aligned.toInt())
        return buf.array()
    }

    private fun fallbackWavValidate(header: ByteArray, fileSize: Long): Pair<Int, Long> {
        if (header.size < 44 || fileSize < 44) return 0 to 0L
        val riff = String(header, 0, 4, Charsets.US_ASCII) == "RIFF"
        val wave = String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
        val fmt = String(header, 12, 4, Charsets.US_ASCII) == "fmt "
        val data = String(header, 36, 4, Charsets.US_ASCII) == "data"
        if (!riff || !wave || !fmt || !data) return 0 to 0L
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val audioFmt = bb.getShort(20).toInt() and 0xFFFF
        val channels = bb.getShort(22).toInt() and 0xFFFF
        val rate = bb.getInt(24).toLong() and 0xFFFFFFFFL
        val bits = bb.getShort(34).toInt() and 0xFFFF
        val hdrData = bb.getInt(40).toLong() and 0xFFFFFFFFL
        if (audioFmt != 1 || channels == 0 || rate == 0L || bits != 16) return 0 to 0L
        val diskData = (fileSize - 44L) and -2L
        val durationMs = (diskData * 1000L) / (rate * channels * 2L)
        return (if (hdrData == diskData) 1 else 2) to durationMs
    }

    internal fun fallbackPackForLang(raw: String): String {
        val norm = normalizeLangCode(raw)
        return TinyAsrCatalog.packs.firstOrNull { pack ->
            pack.languages.any { it.equals(norm, ignoreCase = true) }
        }?.id ?: ""
    }

    internal fun normalizeLangCode(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return "en"
        return when (t.lowercase()) {
            "en", "en-us", "en-gb", "en-in", "en_us", "en_gb", "en_in" -> "en"
            "hi", "hi-in", "hi_in" -> "hi"
            "hi-deva", "hi_deva" -> "hi-Deva"
            "mr", "mr-in", "mr_in" -> "mr"
            "mr-deva", "mr_deva" -> "mr-Deva"
            "ur", "ur-pk", "ur-in" -> "ur"
            "in", "id", "id-id" -> "id"
            "no", "nb", "nb-no", "no-bokmal", "no-bokmål" -> "no-Bokmål"
            "nn", "nn-no", "no-nynorsk" -> "no-Nynorsk"
            "zh", "zh-cn", "zh_cn", "zh-hans", "zh-sg" -> "zh-Hans"
            "zh-tw", "zh_tw", "zh-hk", "zh-hant" -> "zh-Hant"
            "iw", "he", "he-il" -> "he"
            "ku", "ku-kurmanji" -> "ku-Kurmanji"
            "ku-sorani", "ckb" -> "ku-Sorani"
            "uz", "uz-latn" -> "uz-Latn"
            "uz-cyrl" -> "uz-Cyrl"
            else -> {
                TinyAsrCatalog.packs.flatMap { it.languages }.firstOrNull { it.equals(t, ignoreCase = true) }
                    ?: t.lowercase().substringBefore('-').substringBefore('_')
            }
        }
    }

    private fun fallbackLidCandidates(installedPacks: Collection<String>, preferred: Collection<String>): String {
        val allowed = TinyAsrCatalog.packs.filter { it.id in installedPacks }.flatMap { it.languages }.toSet()
        val seen = LinkedHashSet<String>()
        for (p in preferred) {
            val n = normalizeLangCode(p)
            if (n in allowed) seen.add(n)
        }
        for (pack in TinyAsrCatalog.packs) {
            if (pack.id in installedPacks) {
                for (lang in pack.languages) {
                    if ((lang == "hi-Deva" && "hi" in seen) || (lang == "mr-Deva" && "mr" in seen)) continue
                    seen.add(lang)
                }
            }
        }
        return if (seen.isEmpty()) "en" else seen.joinToString(",")
    }

    private fun fallbackFormatSrt(wordsJson: String): String {
        val words = TinyAsrEventParser.parseWords(wordsJson)
        if (words.isEmpty()) return ""
        val sb = StringBuilder()
        var idx = 1
        val chunk = mutableListOf<TimedWord>()
        var start = 0.0
        var end = 0.0
        fun flush() {
            if (chunk.isEmpty()) return
            val txt = TinyAsrEventParser.joinWords(chunk)
            if (txt.isNotEmpty()) {
                sb.append(idx++).append('\n')
                sb.append(formatSrtTime(start)).append(" --> ").append(formatSrtTime(end)).append('\n')
                sb.append(txt).append("\n\n")
            }
            chunk.clear()
        }
        for (w in words) {
            if (w.text == "\n" || w.text == "\n\n") { flush(); continue }
            if (chunk.isEmpty()) start = w.start
            end = if (w.end > w.start) w.end else w.start + 0.3
            chunk.add(w)
            val endsSent = w.text.endsWith(".") || w.text.endsWith("?") || w.text.endsWith("!") ||
                w.text.endsWith("।") || w.text.endsWith("。")
            if (chunk.size >= 10 || (end - start) >= 5.0 || endsSent) flush()
        }
        flush()
        return sb.toString()
    }

    private fun fallbackFormatTimestampedTxt(wordsJson: String): String {
        val words = TinyAsrEventParser.parseWords(wordsJson)
        if (words.isEmpty()) return ""
        val sb = StringBuilder()
        val chunk = mutableListOf<TimedWord>()
        var start = 0.0
        fun flush() {
            if (chunk.isEmpty()) return
            val txt = TinyAsrEventParser.joinWords(chunk)
            if (txt.isNotEmpty()) {
                sb.append('[').append(formatClockTime(start)).append("] ").append(txt).append('\n')
            }
            chunk.clear()
        }
        for (w in words) {
            if (w.text == "\n" || w.text == "\n\n") { flush(); continue }
            if (chunk.isEmpty()) start = w.start
            chunk.add(w)
            val endsSent = w.text.endsWith(".") || w.text.endsWith("?") || w.text.endsWith("!") ||
                w.text.endsWith("।") || w.text.endsWith("。")
            if (chunk.size >= 18 || (w.end - start) >= 12.0 || endsSent) flush()
        }
        flush()
        return sb.toString().trim()
    }

    internal fun formatSrtTime(seconds: Double): String {
        val totalMs = (seconds.coerceAtLeast(0.0) * 1000.0 + 0.5).toLong()
        val ms = totalMs % 1000
        val totalS = totalMs / 1000
        val s = totalS % 60
        val totalM = totalS / 60
        val m = totalM % 60
        val h = totalM / 60
        return "%02d:%02d:%02d,%03d".format(h, m, s, ms)
    }

    internal fun formatClockTime(seconds: Double): String {
        val totalS = seconds.coerceAtLeast(0.0).toLong()
        val s = totalS % 60
        val totalM = totalS / 60
        val m = totalM % 60
        val h = totalM / 60
        return if (h > 0) "%02d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
