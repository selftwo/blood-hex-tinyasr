package ly.anoma.hex.speech

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import java.util.Locale

internal enum class Style { Polished, Casual, Notes, Verbatim }

internal enum class Spoken(val code: String, val label: String, val hasModel: Boolean = true, val labs: Boolean = false) {
    English("en", "English"), Spanish("es", "Español"), German("de", "Deutsch"), Norwegian("no", "Norsk"),
    French("fr", "Français"), Italian("it", "Italiano"), Portuguese("pt", "Português"),
    Russian("ru", "Русский", hasModel = false), Hungarian("hu", "Magyar", hasModel = false),
    Swedish("sv", "Svenska", hasModel = false), Turkish("tr", "Türkçe", hasModel = false),
    Greek("el", "Ελληνικά", hasModel = false),
    Arabic("ar", "العربية", hasModel = false, labs = true),
    Korean("ko", "한국어", hasModel = false, labs = true);

    val layoutCode get() = if (this == Norwegian) "nb" else code
    companion object {
        fun matching(code: String?): Spoken? = when (code) {
            "no", "nb", "nn" -> Norwegian
            else -> entries.firstOrNull { it.code == code }
        }
        fun available(arabicLayout: Boolean = false, koreanLayout: Boolean = false): List<Spoken> =
            entries.filter { !it.labs || (it == Arabic && arabicLayout) || (it == Korean && koreanLayout) }
    }
}

/**
 * Dictation languages backed 100% by Telegram's TinyASR packs.
 * English (`en-es-it-pt`) and Hindi/Marathi/Urdu (`hi-mr-ur`) are pre-bundled offline in the APK;
 * all remaining packs download in one tap inside the Languages tab.
 */
internal enum class DictationLanguage(val code: String, val label: String, val layout: Spoken?) {
    English("en", "English", Spoken.English),
    Hindi("hi", "हिन्दी (Hindi + Hinglish)", Spoken.English),
    HindiDevanagari("hi-Deva", "हिन्दी (Devanagari only)", null),
    Marathi("mr", "मराठी (Marathi)", null),
    Urdu("ur", "اردو (Urdu)", null),
    Spanish("es", "Español", Spoken.Spanish),
    Italian("it", "Italiano", Spoken.Italian),
    Portuguese("pt", "Português", Spoken.Portuguese),
    Tamil("ta", "தமிழ் (Tamil)", null),
    Telugu("te", "తెలుగు (Telugu)", null),
    Kannada("kn", "ಕನ್ನಡ (Kannada)", null),
    Malayalam("ml", "മലയാളം (Malayalam + Manglish)", Spoken.English),
    Gujarati("gu", "ગુજરાતી (Gujarati)", null),
    Punjabi("pa", "ਪੰਜਾਬੀ (Punjabi)", null),
    Bengali("bn", "বাংলা (Bengali)", null),
    French("fr", "Français", Spoken.French),
    German("de", "Deutsch", Spoken.German),
    Arabic("ar", "العربية", Spoken.Arabic),
    Russian("ru", "Русский", Spoken.Russian),
    Ukrainian("uk", "Українська", null),
    Chinese("zh", "中文", null),
    Japanese("ja", "日本語", null),
    Korean("ko", "한국어", Spoken.Korean),
    Indonesian("id", "Indonesia", null),
    Malay("ms", "Melayu", null),
    Vietnamese("vi", "Tiếng Việt", null),
    Thai("th", "ไทย", null),
    Turkish("tr", "Türkçe", Spoken.Turkish),
    Persian("fa", "فارسی", null),
    Hebrew("he", "עברית", null),
    Dutch("nl", "Nederlands", null),
    Polish("pl", "Polski", null),
    Czech("cs", "Čeština", null),
    Norwegian("no", "Norsk", Spoken.Norwegian),
    Swedish("sv", "Svenska", Spoken.Swedish),
    Danish("da", "Dansk", null),
    Hungarian("hu", "Magyar", Spoken.Hungarian),
    Finnish("fi", "Suomi", null),
    Romanian("ro", "Română", null),
    Greek("el", "Ελληνικά", Spoken.Greek);

    val packId: String get() = BloodCoreNative.packForLang(code).ifEmpty { "en-es-it-pt" }

    companion object {
        fun matching(code: String?): DictationLanguage? {
            if (code.isNullOrBlank()) return null
            val lower = code.trim().lowercase()
            return when (lower) {
                "no", "nb", "nn", "no-bokmål", "no-bokmal", "no-nynorsk" -> Norwegian
                "in", "id" -> Indonesian
                "zh", "zh-hans", "zh-hant", "zh-cn", "zh-tw" -> Chinese
                "iw", "he" -> Hebrew
                "hi-deva", "hi_deva" -> HindiDevanagari
                "hi", "hi-in", "hi_in" -> Hindi
                "mr", "mr-deva", "mr-in" -> Marathi
                "en", "en-us", "en-gb", "en-in" -> English
                else -> entries.firstOrNull { it.code.equals(lower, ignoreCase = true) }
                    ?: entries.firstOrNull { it.code.equals(lower.substringBefore('-').substringBefore('_'), ignoreCase = true) }
            }
        }

        fun automatic(keyboard: Spoken?, system: List<String>): DictationLanguage =
            entries.firstOrNull { keyboard != null && it.layout == keyboard && it != Hindi && it != Malayalam }
                ?: system.firstNotNullOfOrNull(::matching) ?: English

        fun candidates(keyboard: DictationLanguage, system: List<String>, picked: DictationLanguage?): List<DictationLanguage> =
            (listOf(keyboard) + system.mapNotNull(::matching) + listOfNotNull(picked)).distinct().take(3)

        const val RECENT_LIMIT = 3
        fun recentFirst(recent: List<DictationLanguage>): List<DictationLanguage> = (recent + entries).distinct()
        fun recorded(recent: List<DictationLanguage>, picked: DictationLanguage): List<DictationLanguage> =
            (listOf(picked) + recent).distinct().take(RECENT_LIMIT)
    }
}

internal data class PhoneLanguage(
    val spoken: DictationLanguage,
    val unsupported: String? = null,
    val others: List<DictationLanguage> = emptyList(),
    val automatic: Boolean = true,
    val listensAmong: List<DictationLanguage> = emptyList()
)

internal fun systemLocales(context: Context): List<Locale> {
    val locales = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        context.getSystemService(LocaleManager::class.java)?.systemLocales else null) ?: Resources.getSystem().configuration.locales
    return (0 until locales.size()).map { locales[it] }
}

internal fun phoneLanguage(chosen: DictationLanguage?, pinned: Spoken?, system: List<Locale>): PhoneLanguage {
    val spoken = chosen ?: DictationLanguage.automatic(pinned, system.map { it.language })
    if (chosen != null || pinned != null) return PhoneLanguage(spoken, automatic = false)
    val unsupported = system.firstOrNull()?.takeIf { DictationLanguage.matching(it.language) == null }
        ?.let { it.getDisplayLanguage(it).replaceFirstChar { c -> c.titlecase(it) } }?.takeIf { it.isNotEmpty() }
    if (unsupported != null) return PhoneLanguage(spoken, unsupported)
    return PhoneLanguage(spoken, others = system.mapNotNull { DictationLanguage.matching(it.language) }.distinct() - spoken)
}

internal fun typingLayout(pinned: Spoken?, spoken: DictationLanguage): Spoken? = (pinned ?: spoken.layout)?.takeIf { it.hasModel }

internal fun swipeUnreadableIn(pinned: Spoken?, spoken: DictationLanguage): String? {
    val layout = pinned ?: spoken.layout
    return when {
        layout == null -> spoken.label
        !layout.hasModel -> layout.label
        else -> null
    }
}

internal data class SpeechOptions(
    val style: Style,
    val spoken: DictationLanguage,
    val clean: Boolean,
    val translate: Boolean,
    val lowercase: Boolean = false,
    val endWithPeriod: Boolean = true,
    val formatLists: Boolean = false,
    val spokenPunctuation: Boolean = false,
    val vocabulary: List<String> = emptyList(),
    val fastEnglish: Boolean = false,
    val fixes: List<DictationFix> = emptyList(),
    val learnFixes: Boolean = false,
    val hints: List<String> = emptyList(),
    val replacements: List<WordReplacement> = emptyList(),
    val candidates: List<DictationLanguage> = emptyList(),
    val fieldHints: List<String> = emptyList(),
    val targetApp: String = ""
) {
    val languages get() = candidates.ifEmpty { listOf(spoken) }
    fun writtenIn(heard: DictationLanguage) = copy(spoken = heard, translate = translate && heard == DictationLanguage.Spanish)
    val recognitionHints: List<String>
        get() {
            val base = if (!learnFixes || translate) vocabulary else hints
            if (translate || fieldHints.isEmpty()) return base
            val seen = base.mapTo(HashSet()) { it.lowercase() }
            return base + fieldHints.filter { seen.add(it.lowercase()) }
        }
    fun withFieldHints(terms: List<String>) = if (translate) this else copy(fieldHints = terms)
}

internal fun recognitionHints(terms: List<String>, learned: List<DictationFix>, learning: Boolean, translated: Boolean) =
    if (learning && !translated) DictationFixes.hints(terms, learned) else terms

internal fun forcedSpellings(terms: List<String>, learned: List<DictationFix>, learning: Boolean, translated: Boolean) =
    if (!learning || translated) terms else terms + DictationFixes.spellings(learned)

internal class SpeechPreferences(private val context: Context) {
    private val prefs = context.getSharedPreferences("speech", Context.MODE_PRIVATE)
    private val fixes by lazy { DictationFixStore(context) }

    var style: Style
        get() = Style.entries.firstOrNull { it.name == prefs.getString("style", null) } ?: Style.Polished
        set(value) { prefs.edit().putString("style", value.name).apply() }

    var language: DictationLanguage?
        get() = DictationLanguage.matching(prefs.getString("spoken", null))
        set(value) {
            val edit = prefs.edit().putString("spoken", value?.code)
            if (value != null) edit.putString("picked", value.code)
            edit.apply()
        }

    var recentLanguages: List<DictationLanguage>
        get() = prefs.getString("recentLanguages", null)?.split(',').orEmpty()
            .mapNotNull { DictationLanguage.matching(it) }.distinct().take(DictationLanguage.RECENT_LIMIT)
        set(value) { prefs.edit().putString("recentLanguages", value.joinToString(",") { it.code }).apply() }

    private val typing = context.getSharedPreferences("typing", Context.MODE_PRIVATE)
    private fun phoneLanguages() = systemLocales(context).map { it.language }

    val automaticLanguage: DictationLanguage
        get() = DictationLanguage.automatic(Spoken.matching(typing.getString("layout", null)), phoneLanguages())
    val spoken: DictationLanguage
        get() = language ?: automaticLanguage
    val phoneLanguage: PhoneLanguage
        get() = phoneLanguage(language, Spoken.matching(typing.getString("layout", null)), systemLocales(context))
            .copy(listensAmong = candidates.takeIf { it.size > 1 } ?: emptyList())

    /** TinyLID auto-language detection across installed packs (English + Hindi out of the box!). */
    var listenForLanguage: Boolean
        get() = prefs.getBoolean("listenForLanguage", true)
        set(value) { prefs.edit().putBoolean("listenForLanguage", value).apply() }

    /** Save every dictation's audio + word timestamps into the Wispr Flow Recordings Hub. */
    var saveRecordings: Boolean
        get() = prefs.getBoolean("saveRecordings", true)
        set(value) { prefs.edit().putBoolean("saveRecordings", value).apply() }

    val automaticCandidates: List<DictationLanguage>
        get() = if (!listenForLanguage) listOf(automaticLanguage)
            else DictationLanguage.candidates(automaticLanguage, phoneLanguages(), DictationLanguage.matching(prefs.getString("picked", null)))

    val candidates: List<DictationLanguage>
        get() = if (language != null || !listenForLanguage) emptyList() else automaticCandidates

    val translatable get() = false // Pure TinyASR transcribes directly in the spoken language

    var clean: Boolean
        get() = prefs.getBoolean("clean", true)
        set(value) { prefs.edit().putBoolean("clean", value).apply() }
    var translation: Boolean
        get() = false
        set(_) {}
    var lowercase: Boolean
        get() = prefs.getBoolean("lowercase", false)
        set(value) { prefs.edit().putBoolean("lowercase", value).apply() }
    var endWithPeriod: Boolean
        get() = prefs.getBoolean("endWithPeriod", true)
        set(value) { prefs.edit().putBoolean("endWithPeriod", value).apply() }
    var formatLists: Boolean
        get() = prefs.getBoolean("formatLists", true)
        set(value) { prefs.edit().putBoolean("formatLists", value).apply() }
    var spokenPunctuation: Boolean
        get() = prefs.getBoolean("spokenPunctuation", true)
        set(value) { prefs.edit().putBoolean("spokenPunctuation", value).apply() }
    var customVocabulary: Boolean
        get() = prefs.getBoolean("customVocabulary", false)
        set(value) { prefs.edit().putBoolean("customVocabulary", value).apply() }
    var vocabularyTerms: List<String>
        get() = prefs.getString("vocabularyTerms", null)?.split('\n').orEmpty().filter(String::isNotEmpty)
        set(value) { prefs.edit().putString("vocabularyTerms", VocabularySpelling.sanitize(value).joinToString("\n")).apply() }
    var wordReplacements: List<WordReplacement>
        get() = WordReplacements.decode(prefs.getString("wordReplacements", null).orEmpty())
        set(value) { prefs.edit().putString("wordReplacements", WordReplacements.encode(WordReplacements.valid(value))).apply() }
    var fastEnglish: Boolean
        get() = false
        set(_) {}
    var fastEnglishOffByHand: Boolean
        get() = false
        set(_) {}
    var pickModel: Boolean
        get() = false
        set(_) {}
    var learnFixes: Boolean
        get() = prefs.getBoolean("learnFixes", false)
        set(value) { prefs.edit().putBoolean("learnFixes", value).apply() }
    var signature: Boolean
        get() = prefs.getBoolean("signature", false)
        set(value) { prefs.edit().putBoolean("signature", value).apply() }
    var signatureText: String
        get() = prefs.getString("signatureText", Signature.DEFAULT_TEXT)
            ?.takeIf { Signature.textProblem(it) == null }?.trim() ?: Signature.DEFAULT_TEXT
        set(value) { prefs.edit().putString("signatureText", value).apply() }
    var signatureSameLine: Boolean
        get() = prefs.getBoolean("signatureSameLine", false)
        set(value) { prefs.edit().putBoolean("signatureSameLine", value).apply() }
    var dictationSounds: Boolean
        get() = prefs.getBoolean("dictationSounds", false)
        set(value) { prefs.edit().putBoolean("dictationSounds", value).apply() }
    var soundSet: SoundSet
        get() = SoundSet.matching(prefs.getString("soundSet", null))
        set(value) { prefs.edit().putString("soundSet", value.name).apply() }
    var fieldWords: Boolean
        get() = prefs.getBoolean("fieldWords", false)
        set(value) { prefs.edit().putBoolean("fieldWords", value).apply() }

    fun options(nextEnglish: Boolean?, targetApp: String = ""): SpeechOptions {
        val learned = if (learnFixes) fixes.active() else emptyList()
        val terms = if (customVocabulary) vocabularyTerms else emptyList()
        val vocabulary = forcedSpellings(terms, learned, learnFixes, false)
        return SpeechOptions(
            style = style,
            spoken = spoken,
            clean = clean,
            translate = false,
            lowercase = lowercase,
            endWithPeriod = endWithPeriod,
            formatLists = formatLists,
            spokenPunctuation = spokenPunctuation,
            vocabulary = vocabulary,
            fastEnglish = false,
            fixes = learned,
            learnFixes = learnFixes,
            hints = recognitionHints(terms, learned, learnFixes, false),
            replacements = if (customVocabulary) wordReplacements else emptyList(),
            candidates = candidates,
            targetApp = targetApp
        )
    }
}
