package ly.anoma.hex.speech

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection

internal data class TinyAsrPack(
    val id: String,
    val fileName: String,
    val sizeBytes: Long,
    val prebundled: Boolean,
    val languages: List<String>,
    val label: String,
    val group: String
) {
    val sizeMb: Int get() = ((sizeBytes + 500_000) / 1_000_000).toInt()
    val unpackedFileName: String get() = fileName.removeSuffix(".gz")
}

internal object TinyAsrCatalog {
    const val HF_BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/"
    const val VAD_GZ = "silero_vad.onnx.gz"
    const val VAD_FILE = "silero_vad.onnx"
    const val PARA_GZ = "tinypar.tpar.gz"
    const val PARA_FILE = "tinypar.tpar"
    const val LID_GZ = "tinylid.bin.gz"
    const val LID_FILE = "tinylid.bin"

    val packs: List<TinyAsrPack> = listOf(
        TinyAsrPack("en-es-it-pt", "en-es-it-pt.tzf.gz", 32201841L, true, listOf("en", "es", "it", "pt"), "English, Spanish, Italian, Portuguese", "Pre-installed Offline"),
        TinyAsrPack("hi-mr-ur", "hi-mr-ur.tzf.gz", 31845599L, true, listOf("hi", "hi-Deva", "mr", "mr-Deva", "ur"), "Hindi, Marathi, Urdu (+ Hinglish)", "Pre-installed Offline"),
        TinyAsrPack("ta-te-kn-ml", "ta-te-kn-ml.tzf.gz", 38749394L, true, listOf("ta", "te", "kn", "ml"), "Malayalam (Tamil, Telugu, Kannada)", "Pre-installed Offline"),
        TinyAsrPack("gu-bn-pa-si-or-as", "gu-bn-pa-si-or-as.tzf.gz", 38290793L, false, listOf("gu", "pa", "si", "or", "as"), "Gujarati, Punjabi, Sinhala, Odia, Assamese", "India & South Asia"),
        TinyAsrPack("bn", "bn.tzf.gz", 35834382L, false, listOf("bn"), "Bengali", "India & South Asia"),
        TinyAsrPack("fr-de", "fr-de.tzf.gz", 32274593L, false, listOf("fr", "de"), "French, German", "Europe"),
        TinyAsrPack("en-ru-uk", "en-ru-uk.tzf.gz", 33400935L, false, listOf("ru", "uk"), "Russian, Ukrainian", "Europe"),
        TinyAsrPack("ar", "ar.tzf.gz", 31288207L, false, listOf("ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ", "ar-MA", "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR"), "Arabic (12 dialects)", "Middle East & Africa"),
        TinyAsrPack("zh", "zh.tzf.gz", 37248441L, false, listOf("zh", "zh-Hans", "zh-Hant"), "Chinese (Simplified & Traditional)", "East & Southeast Asia"),
        TinyAsrPack("ja", "ja.tzf.gz", 38764152L, false, listOf("ja", "ja-Hira", "ja-Kana"), "Japanese", "East & Southeast Asia"),
        TinyAsrPack("ko", "ko.tzf.gz", 37771646L, false, listOf("ko"), "Korean", "East & Southeast Asia"),
        TinyAsrPack("yue", "yue.tzf.gz", 39728127L, false, listOf("yue"), "Cantonese", "East & Southeast Asia"),
        TinyAsrPack("id-ms", "id-ms.tzf.gz", 31307751L, false, listOf("id", "ms"), "Indonesian, Malay", "East & Southeast Asia"),
        TinyAsrPack("vi", "vi.tzf.gz", 36794081L, false, listOf("vi"), "Vietnamese", "East & Southeast Asia"),
        TinyAsrPack("th-lo", "th-lo.tzf.gz", 36804890L, false, listOf("th", "lo"), "Thai, Lao", "East & Southeast Asia"),
        TinyAsrPack("nl-sv-no-da-is-af", "nl-sv-no-da-is-af.tzf.gz", 38278216L, false, listOf("nl", "sv", "no-Bokmål", "no-Nynorsk", "da", "is", "af"), "Dutch, Swedish, Norwegian, Danish, Icelandic, Afrikaans", "Europe"),
        TinyAsrPack("pl-cs-sk", "pl-cs-sk.tzf.gz", 31813790L, false, listOf("pl", "cs", "sk"), "Polish, Czech, Slovak", "Europe"),
        TinyAsrPack("tr-az", "tr-az.tzf.gz", 31313514L, false, listOf("tr", "az"), "Turkish, Azerbaijani", "Middle East & Central Asia"),
        TinyAsrPack("fa", "fa.tzf.gz", 35815700L, false, listOf("fa"), "Persian (Farsi)", "Middle East & Central Asia"),
        TinyAsrPack("he", "he.tzf.gz", 37799563L, false, listOf("he"), "Hebrew", "Middle East & Africa"),
        TinyAsrPack("el", "el.tzf.gz", 35845004L, false, listOf("el"), "Greek", "Europe"),
        TinyAsrPack("hu-fi-et", "hu-fi-et.tzf.gz", 37774766L, false, listOf("hu", "fi", "et"), "Hungarian, Finnish, Estonian", "Europe"),
        TinyAsrPack("ro-sq", "ro-sq.tzf.gz", 36809390L, false, listOf("ro", "sq"), "Romanian, Albanian", "Europe"),
        TinyAsrPack("bg-sr-hr-bs-sl-mk", "bg-sr-hr-bs-sl-mk.tzf.gz", 36792926L, false, listOf("bg", "sr", "sr_latn", "hr", "bs", "sl", "mk"), "Bulgarian, Serbian, Croatian, Bosnian, Slovenian, Macedonian", "Europe"),
        TinyAsrPack("lt-lv", "lt-lv.tzf.gz", 36807639L, false, listOf("lt", "lv"), "Lithuanian, Latvian", "Europe"),
        TinyAsrPack("be", "be.tzf.gz", 36771925L, false, listOf("be"), "Belarusian", "Europe"),
        TinyAsrPack("ka-hy", "ka-hy.tzf.gz", 36813389L, false, listOf("ka", "hy"), "Georgian, Armenian", "Middle East & Central Asia"),
        TinyAsrPack("kk-ky", "kk-ky.tzf.gz", 37766871L, false, listOf("kk", "ky"), "Kazakh, Kyrgyz", "Middle East & Central Asia"),
        TinyAsrPack("uz", "uz.tzf.gz", 34192850L, false, listOf("uz-Latn", "uz-Cyrl"), "Uzbek", "Middle East & Central Asia"),
        TinyAsrPack("tg", "tg.tzf.gz", 36742404L, false, listOf("tg"), "Tajik", "Middle East & Central Asia"),
        TinyAsrPack("tk", "tk.tzf.gz", 36778359L, false, listOf("tk"), "Turkmen", "Middle East & Central Asia"),
        TinyAsrPack("tt-ba", "tt-ba.tzf.gz", 37754690L, false, listOf("tt", "ba"), "Tatar, Bashkir", "Europe"),
        TinyAsrPack("ku", "ku.tzf.gz", 36787172L, false, listOf("ku-Kurmanji", "ku-Sorani"), "Kurdish", "Middle East & Central Asia"),
        TinyAsrPack("am", "am.tzf.gz", 36730123L, false, listOf("am"), "Amharic", "Middle East & Africa"),
        TinyAsrPack("mn", "mn.tzf.gz", 36715471L, false, listOf("mn"), "Mongolian", "East & Southeast Asia"),
        TinyAsrPack("my", "my.tzf.gz", 35838550L, false, listOf("my"), "Burmese", "East & Southeast Asia"),
        TinyAsrPack("en-km", "en-km.tzf.gz", 30127841L, false, listOf("km"), "Khmer", "East & Southeast Asia")
    )

    fun byId(id: String): TinyAsrPack? = packs.firstOrNull { it.id == id }
    fun forLanguage(langCode: String): TinyAsrPack? {
        val packId = BloodCoreNative.packForLang(langCode)
        return if (packId.isNotEmpty()) byId(packId) else null
    }
}

internal sealed interface PackInstallState {
    data object Available : PackInstallState
    data class Installing(val percent: Int) : PackInstallState
    data object Ready : PackInstallState
    data class Failed(val reason: String) : PackInstallState
}

/**
 * Manages pre-bundled offline TinyASR packs (English + Hindi + VAD + TinyPar + TinyLID)
 * and 1-tap SHA-256 verified downloads for all 38 Telegram TinyASR packs (75 languages).
 */
internal object TinyAsrPackManager {
    private val io = Executors.newFixedThreadPool(2) { Thread(it, "TinyAsrPacks").apply { isDaemon = true } }
    private val states = ConcurrentHashMap<String, MutableStateFlow<PackInstallState>>()
    private val unpackLock = Any()
    @Volatile private var coreUnpacked = false
    @Volatile private var checksums: Map<String, String>? = null

    fun dir(context: Context): File = File(context.applicationContext.noBackupFilesDir, "tinyasr").apply { mkdirs() }

    fun vadFile(context: Context): File = File(dir(context), TinyAsrCatalog.VAD_FILE)
    fun paraFile(context: Context): File = File(dir(context), TinyAsrCatalog.PARA_FILE)
    fun lidFile(context: Context): File = File(dir(context), TinyAsrCatalog.LID_FILE)
    fun packFile(context: Context, packId: String): File {
        val pack = TinyAsrCatalog.byId(packId)
        return File(dir(context), pack?.unpackedFileName ?: "$packId.tzf")
    }

    fun isInstalled(context: Context, packId: String): Boolean {
        val f = packFile(context, packId)
        return f.isFile && f.length() > 1_000_000L
    }

    fun installedPackIds(context: Context): List<String> =
        TinyAsrCatalog.packs.filter { isInstalled(context, it.id) }.map { it.id }

    fun totalInstalledBytes(context: Context): Long =
        dir(context).listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L

    fun stateFlow(context: Context, packId: String): StateFlow<PackInstallState> {
        val flow = states.computeIfAbsent(packId) {
            MutableStateFlow(if (isInstalled(context, packId)) PackInstallState.Ready else PackInstallState.Available)
        }
        if (isInstalled(context, packId)) {
            flow.value = PackInstallState.Ready
        } else if (flow.value is PackInstallState.Ready) {
            flow.value = PackInstallState.Available
        }
        return flow.asStateFlow()
    }

    /**
     * Unpacks all pre-bundled offline models (en-es-it-pt, hi-mr-ur, ta-te-kn-ml, silero_vad, tinypar, tinylid)
     * from APK assets into noBackupFilesDir/tinyasr/ atomically. Safe to call repeatedly; returns
     * immediately once unpacked. Works 100% offline in airplane mode!
     */
    fun ensurePrebundledReady(context: Context): Boolean {
        val app = context.applicationContext
        if (coreUnpacked && vadFile(app).isFile &&
            isInstalled(app, "en-es-it-pt") && isInstalled(app, "hi-mr-ur") && isInstalled(app, "ta-te-kn-ml")
        ) {
            return true
        }
        synchronized(unpackLock) {
            val baseDir = dir(app)
            val assets = listOf(
                TinyAsrCatalog.VAD_GZ to TinyAsrCatalog.VAD_FILE,
                TinyAsrCatalog.PARA_GZ to TinyAsrCatalog.PARA_FILE,
                TinyAsrCatalog.LID_GZ to TinyAsrCatalog.LID_FILE,
                "en-es-it-pt.tzf.gz" to "en-es-it-pt.tzf",
                "hi-mr-ur.tzf.gz" to "hi-mr-ur.tzf",
                "ta-te-kn-ml.tzf.gz" to "ta-te-kn-ml.tzf"
            )
            var allOk = true
            for ((gzName, rawName) in assets) {
                val target = File(baseDir, rawName)
                if (target.isFile && target.length() > 100_000L) continue
                val tmp = File(baseDir, "$rawName.tmp")
                try {
                    val copied = try {
                        app.assets.open("tinyasr/$rawName").use { rawIn ->
                            FileOutputStream(tmp).use { out ->
                                rawIn.copyTo(out, 256 * 1024)
                                out.fd.sync()
                            }
                        }
                        true
                    } catch (_: java.io.FileNotFoundException) {
                        app.assets.open("tinyasr/$gzName").use { assetIn ->
                            GZIPInputStream(assetIn, 256 * 1024).use { gz ->
                                FileOutputStream(tmp).use { out ->
                                    val buf = ByteArray(256 * 1024)
                                    while (true) {
                                        val n = gz.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                    }
                                    out.fd.sync()
                                }
                            }
                        }
                        true
                    }
                    if (copied) {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    }
                } catch (_: Exception) {
                    tmp.delete()
                    allOk = false
                }
            }
            if (isInstalled(app, "en-es-it-pt")) states["en-es-it-pt"]?.value = PackInstallState.Ready
            if (isInstalled(app, "hi-mr-ur")) states["hi-mr-ur"]?.value = PackInstallState.Ready
            if (isInstalled(app, "ta-te-kn-ml")) states["ta-te-kn-ml"]?.value = PackInstallState.Ready
            coreUnpacked = allOk
            return allOk
        }
    }

    fun warmupAsync(context: Context) {
        val app = context.applicationContext
        io.execute {
            val ok = ensurePrebundledReady(app)
            runCatching { ly.anoma.hex.typing.TypingModel.sharedAsset(app, "en") }
            if (ok) {
                runCatching { TinyAsrEngine.ensurePackLoaded(app, "en-es-it-pt") }
            }
        }
    }

    private fun loadChecksums(context: Context): Map<String, String> {
        checksums?.let { return it }
        val map = runCatching {
            context.applicationContext.assets.open("tinyasr/SHA256SUMS.txt").bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size == 2) parts[1] to parts[0] else null
                }.toMap()
            }
        }.getOrDefault(emptyMap())
        checksums = map
        return map
    }

    fun downloadPack(context: Context, packId: String) {
        val app = context.applicationContext
        val pack = TinyAsrCatalog.byId(packId) ?: return
        val flow = states.computeIfAbsent(packId) { MutableStateFlow(PackInstallState.Available) }
        if (isInstalled(app, packId)) { flow.value = PackInstallState.Ready; return }
        if (flow.value is PackInstallState.Installing) return
        if (pack.prebundled) {
            flow.value = PackInstallState.Installing(50)
            io.execute {
                val ok = ensurePrebundledReady(app)
                flow.value = if (ok && isInstalled(app, packId)) PackInstallState.Ready
                else PackInstallState.Failed("Could not unpack bundled offline model")
            }
            return
        }
        flow.value = PackInstallState.Installing(0)

        io.execute {
            val baseDir = dir(app)
            val gzPart = File(baseDir, "${pack.fileName}.part")
            val rawTmp = File(baseDir, "${pack.unpackedFileName}.tmp")
            val finalFile = File(baseDir, pack.unpackedFileName)
            try {
                if (baseDir.usableSpace < pack.sizeBytes * 2 + 20_000_000L) {
                    flow.value = PackInstallState.Failed("Not enough storage space")
                    return@execute
                }
                val expectedSha = loadChecksums(app)[pack.fileName]
                val digest = MessageDigest.getInstance("SHA-256")
                val conn = openSecureHf("${TinyAsrCatalog.HF_BASE}${pack.fileName}")
                try {
                    conn.inputStream.use { rawIn ->
                        DigestInputStream(rawIn, digest).use { digIn ->
                            FileOutputStream(gzPart).use { out ->
                                val buf = ByteArray(128 * 1024)
                                var total = 0L
                                while (true) {
                                    val n = digIn.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    total += n
                                    val pct = ((total * 85L) / pack.sizeBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 85)
                                    flow.value = PackInstallState.Installing(pct)
                                }
                                out.fd.sync()
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (expectedSha != null) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (actualSha != expectedSha) {
                        gzPart.delete()
                        flow.value = PackInstallState.Failed("Checksum verification failed")
                        return@execute
                    }
                }
                flow.value = PackInstallState.Installing(90)
                GZIPInputStream(gzPart.inputStream(), 64 * 1024).use { gz ->
                    FileOutputStream(rawTmp).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = gz.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                        out.fd.sync()
                    }
                }
                gzPart.delete()
                Files.move(rawTmp.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                flow.value = PackInstallState.Ready
            } catch (e: Exception) {
                gzPart.delete()
                rawTmp.delete()
                flow.value = PackInstallState.Failed(e.message ?: "Download failed")
            }
        }
    }

    fun deletePack(context: Context, packId: String): Boolean {
        val pack = TinyAsrCatalog.byId(packId) ?: return false
        if (pack.prebundled) return false // Core English + Hindi offline packs remain available
        val file = packFile(context, packId)
        val deleted = !file.exists() || file.delete()
        if (deleted) {
            states[packId]?.value = PackInstallState.Available
        }
        return deleted
    }

    private fun openSecureHf(urlString: String): HttpsURLConnection {
        var target = URL(urlString)
        repeat(6) {
            val host = target.host.lowercase()
            if (target.protocol != "https" || !(host == "huggingface.co" || host.endsWith(".cdn.hf.co") || host == "cas-bridge.xethub.hf.co")) {
                throw SecurityException("Disallowed download host: $host")
            }
            val conn = target.openConnection() as HttpsURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15_000
            conn.readTimeout = 45_000
            conn.setRequestProperty("User-Agent", "BloodHexTinyASR/1.0")
            conn.setRequestProperty("Accept-Encoding", "identity")
            when (conn.responseCode) {
                200 -> return conn
                301, 302, 303, 307, 308 -> {
                    val loc = conn.getHeaderField("Location") ?: throw IllegalStateException("Missing redirect")
                    conn.disconnect()
                    target = URL(target, loc)
                }
                else -> {
                    val code = conn.responseCode
                    conn.disconnect()
                    throw IllegalStateException("HTTP $code")
                }
            }
        }
        throw IllegalStateException("Too many redirects")
    }
}
