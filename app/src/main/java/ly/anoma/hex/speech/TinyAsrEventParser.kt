package ly.anoma.hex.speech

import org.json.JSONArray
import org.json.JSONObject

internal data class TimedWord(
    val text: String,
    val start: Double,
    val end: Double,
    val join: Boolean = false
)

internal data class StreamSnapshot(
    val committedText: String,
    val partialText: String,
    val fullText: String,
    val wordCount: Int,
    val eouDetected: Boolean,
    val committedWords: List<TimedWord>,
    val stateJson: String
)

/**
 * Parses TinyASR JSON events and merges them via our Blood core engine (`libhexblood.so`),
 * with an identical Kotlin fallback for JVM unit tests.
 */
internal object TinyAsrEventParser {
    private val attachedPunct = setOf(".", ",", "!", "?", ";", ":", ")", "]", "}", "।", "。", "，", "？", "！", "\n", "\n\n")

    fun parseWords(wordsJson: String?): List<TimedWord> {
        if (wordsJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(wordsJson)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        TimedWord(
                            text = o.optString("text", ""),
                            start = o.optDouble("start", 0.0),
                            end = o.optDouble("end", 0.0),
                            join = o.optBoolean("join", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun wordsToJson(words: List<TimedWord>): String {
        val arr = JSONArray()
        for (w in words) {
            val o = JSONObject()
            o.put("text", w.text)
            o.put("start", w.start)
            o.put("end", w.end)
            if (w.join) o.put("join", true)
            arr.put(o)
        }
        return arr.toString()
    }

    fun joinWords(words: List<TimedWord>): String {
        val sb = StringBuilder()
        for (w in words) {
            val t = w.text
            if (t.isEmpty()) continue
            if (t == "\n" || t == "\n\n") {
                if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append(t)
                continue
            }
            if (sb.isNotEmpty() && !w.join && t !in attachedPunct && !t.startsWith("\n") &&
                !sb.endsWith("\n") && !sb.endsWith(" ") && !sb.endsWith("(") && !sb.endsWith("[") && !sb.endsWith("\"")
            ) {
                sb.append(' ')
            }
            sb.append(t)
        }
        return sb.toString().trim()
    }

    fun merge(prev: StreamSnapshot?, eventsJson: String?): StreamSnapshot {
        val prevStateJson = prev?.stateJson ?: ""
        val evJson = eventsJson ?: "[]"
        // Primary path: native Blood core engine (`libhexblood.so`)
        BloodCoreNative.mergeEvents(prevStateJson, evJson)?.let { viewJson ->
            runCatching {
                val obj = JSONObject(viewJson)
                val stateObj = obj.optJSONObject("state") ?: JSONObject()
                val committed = parseWords(stateObj.optJSONArray("committed")?.toString())
                return StreamSnapshot(
                    committedText = obj.optString("committed_text", ""),
                    partialText = obj.optString("partial_text", ""),
                    fullText = obj.optString("full_text", ""),
                    wordCount = obj.optInt("word_count", 0),
                    eouDetected = obj.optBoolean("eou_detected", false),
                    committedWords = committed,
                    stateJson = stateObj.toString()
                )
            }
        }
        // Fallback path for pure-JVM unit tests
        val committed = prev?.committedWords?.toMutableList() ?: mutableListOf()
        var open = emptyList<TimedWord>()
        var tail = emptyList<TimedWord>()
        var eou = false
        runCatching {
            val arr = JSONArray(evJson)
            for (i in 0 until arr.length()) {
                val ev = arr.optJSONObject(i) ?: continue
                when (ev.optString("type")) {
                    "commit" -> {
                        committed.addAll(parseWords(ev.optJSONArray("words")?.toString()))
                        open = emptyList(); tail = emptyList()
                    }
                    "replace" -> {
                        committed.clear()
                        committed.addAll(parseWords(ev.optJSONArray("words")?.toString()))
                        open = emptyList(); tail = emptyList()
                    }
                    "partial" -> {
                        open = parseWords(ev.optJSONArray("open")?.toString())
                        tail = parseWords(ev.optJSONArray("tail")?.toString())
                    }
                    "eou" -> {
                        if (ev.optDouble("p", 0.0) > 0.5) eou = true
                    }
                }
            }
        }
        val partialWords = open + tail
        val allWords = committed + partialWords
        val count = allWords.count { it.text.trim().let { t -> t.isNotEmpty() && t != "\n" && t != "\n\n" } }
        return StreamSnapshot(
            committedText = joinWords(committed),
            partialText = joinWords(partialWords),
            fullText = joinWords(allWords),
            wordCount = count,
            eouDetected = eou,
            committedWords = committed,
            stateJson = ""
        )
    }
}
