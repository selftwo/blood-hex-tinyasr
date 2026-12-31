package ly.anoma.hex

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import ly.anoma.hex.keyboard.speechNote
import ly.anoma.hex.speech.*
import ly.anoma.hex.typing.TypingPreferences
import ly.anoma.hex.updates.Updates

internal data class Setup(val mic: Boolean = false, val enabled: Boolean = false, val chosen: Boolean = false,
                         val micNeedsSettings: Boolean = false) {
    val ready get() = mic && enabled && chosen
    /** Setup's one button: the next step Android needs a person for, in order, so a step already done is skipped. */
    val next get() = when {
        !mic -> if (micNeedsSettings) Next.MicrophoneSettings else Next.Microphone
        !enabled -> Next.Keyboard
        !chosen -> Next.Choose
        else -> Next.Try
    }
}
internal enum class Next(val label: Int) {
    Microphone(R.string.setup_next_microphone), MicrophoneSettings(R.string.setup_next_settings),
    Keyboard(R.string.setup_next_keyboard), Choose(R.string.setup_next_choose), Try(R.string.setup_next_try)
}

class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_PAGE = "ly.anoma.hex.extra.page"
        const val PAGE_KEYBOARD = "keyboard"
        const val PAGE_DIAGNOSTICS = "diagnostics"
        const val PAGE_RECORDINGS = "recordings"
        const val PAGE_LANGUAGES = "languages"
    }
    private val prefs by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val imm by lazy { getSystemService(InputMethodManager::class.java) }
    private var setup by mutableStateOf(Setup())
    private var page by mutableIntStateOf(0)
    private var activeTab by mutableIntStateOf(0) // 0=Recordings, 1=Languages, 2=Keyboard & Settings
    private val speech by lazy { SpeechPreferences(this) }
    private val typing by lazy { TypingPreferences(this) }
    private var phase by mutableStateOf(SpeechPhase.Idle)
    private var liveUpdate by mutableStateOf<LiveDictationUpdate?>(null)
    private var isPaused by mutableStateOf(false)
    private var transcript by mutableStateOf("")
    private var notice by mutableStateOf<String?>(null)
    private var enabling: Boolean
        get() = prefs.getBoolean("enabling", false)
        set(value) { prefs.edit().putBoolean("enabling", value).apply() }
    private lateinit var capture: MicCapture
    private val changed = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refresh()
    }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        TinyAsrPackManager.warmupAsync(applicationContext)
        Thread { ly.anoma.hex.recordings.RecordingStore.refresh(applicationContext) }.start()

        capture = MicCapture(
            applicationContext,
            LocalSpeech(applicationContext),
            DictationPlace.Home,
            update = { next, reason ->
                phase = next
                if (next == SpeechPhase.Idle) { liveUpdate = null; isPaused = false }
                notice = speechNote(reason)
                window.keepAwake(next)
            },
            meter = {},
            insert = { text, _, _, _ -> transcript = text },
            liveUpdate = { upd ->
                val prev = liveUpdate
                liveUpdate = if (upd.previewText.isBlank() && prev != null) {
                    prev.copy(elapsedMs = upd.elapsedMs, languageLabel = upd.languageLabel)
                } else upd
            }
        )
        page = prefs.getInt("page", 1).coerceIn(1, 3)
        activeTab = savedInstanceState?.getInt("activeTab", 0) ?: 0
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        val startPage = if (savedInstanceState == null && !fromHistory) intent.getStringExtra(EXTRA_PAGE) else null
        intent.removeExtra(EXTRA_PAGE)
        when (startPage) {
            PAGE_KEYBOARD, PAGE_DIAGNOSTICS -> { page = 3; activeTab = 2 }
            PAGE_RECORDINGS -> { page = 3; activeTab = 0 }
            PAGE_LANGUAGES -> { page = 3; activeTab = 1 }
        }
        if (savedInstanceState == null && !fromHistory) {
            handleIncomingAudioIntent(intent)
        }

        if (BuildConfig.DEBUG) ly.anoma.hex.feedback.Feedback.dropFirstResponse = intent.getBooleanExtra("feedback_drop_first_response", false)
        if (BuildConfig.DEBUG) intent.getStringExtra("cpu_capacity")?.let { given ->
            SpeechModel.capacityOverride = given.split(',').map { it.trim().toIntOrNull() }
        }
        for (name in listOf(Settings.Secure.DEFAULT_INPUT_METHOD, Settings.Secure.ENABLED_INPUT_METHODS))
            contentResolver.registerContentObserver(Settings.Secure.getUriFor(name), false, changed)
        refresh()
        setContent {
            HexTheme {
                BackHandler(page == 2) { go(1) }
                BackHandler(page == 1 && setup.ready) { go(3) }
                // TinyASR English & Hindi packs are pre-bundled offline -> Ready immediately!
                val model = ModelStore.State.Ready
                if (page == 3) {
                    Scaffold(
                        bottomBar = {
                            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceVariant) {
                                NavigationBarItem(
                                    selected = activeTab == 0,
                                    onClick = { activeTab = 0 },
                                    icon = { Icon(painterResource(R.drawable.ic_mic), contentDescription = "Recordings", modifier = Modifier.size(22.dp)) },
                                    label = { Text("Recordings") }
                                )
                                NavigationBarItem(
                                    selected = activeTab == 1,
                                    onClick = { activeTab = 1 },
                                    icon = { Icon(painterResource(R.drawable.ic_tools), contentDescription = "Languages", modifier = Modifier.size(22.dp)) },
                                    label = { Text("Languages") }
                                )
                                NavigationBarItem(
                                    selected = activeTab == 2,
                                    onClick = { activeTab = 2 },
                                    icon = { Icon(painterResource(R.drawable.ic_keyboard), contentDescription = "Keyboard", modifier = Modifier.size(22.dp)) },
                                    label = { Text("Keyboard") }
                                )
                            }
                        }
                    ) { innerPadding ->
                        Box(Modifier.fillMaxSize().padding(innerPadding)) {
                            when (activeTab) {
                                0 -> ly.anoma.hex.recordings.RecordingsHubScreen(
                                    phase = phase,
                                    live = liveUpdate,
                                    notice = notice,
                                    onToggleRecord = ::dictate,
                                    onTogglePause = { isPaused = capture.togglePause() },
                                    isPaused = isPaused,
                                    onCancelRecord = { capture.cancel(sound = true) }
                                )
                                1 -> LanguagesScreen(speech)
                                else -> HexSettings(
                                    setup, speech, typing, model, {},
                                    phase, transcript, notice, ::dictate, { capture.cancel(sound = true) },
                                    { transcript = "" }, { go(it) },
                                    { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                                    startPage = startPage,
                                    insideScaffold = true
                                )
                            }
                        }
                    }
                } else {
                    SetupScreen(
                        page, setup, ::go, ::askForMic,
                        enable = { enabling = true; startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                        choose = { imm.showInputMethodPicker() },
                        model = model,
                        download = { TinyAsrPackManager.warmupAsync(applicationContext) },
                        rowAction = { TinyAsrPackManager.warmupAsync(applicationContext) },
                        language = remember(LocalConfiguration.current) { speech.phoneLanguage }
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("activeTab", activeTab)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (intent.getStringExtra(EXTRA_PAGE)) {
            PAGE_RECORDINGS -> { page = 3; activeTab = 0 }
            PAGE_LANGUAGES -> { page = 3; activeTab = 1 }
            PAGE_KEYBOARD, PAGE_DIAGNOSTICS -> { page = 3; activeTab = 2 }
        }
        handleIncomingAudioIntent(intent)
    }

    private fun handleIncomingAudioIntent(intent: Intent?) {
        if (intent == null) return
        val uri: Uri = when (intent.action) {
            Intent.ACTION_SEND -> if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        } ?: return
        val mime = intent.type ?: contentResolver.getType(uri)
        if (mime?.startsWith("audio/") != true) return
        page = 3
        activeTab = 0
        notice = "Importing & transcribing shared audio with TinyASR…"
        Thread {
            val imported = ly.anoma.hex.recordings.RecordingStore.importAudioToWav(applicationContext, uri)
            if (imported != null) {
                val (id, wavFile) = imported
                val res = TinyAsrEngine.transcribeWavFile(applicationContext, wavFile, null)
                val durMs = ((wavFile.length() - 44L).coerceAtLeast(0L) * 1000L) / 32_000L
                val formatted = if (res != null) {
                    val lang = DictationLanguage.matching(res.language)
                    val base = speech.options(null)
                    val opts = if (lang != null) base.writtenIn(lang) else base
                    SpokenText.format(res.text, opts).ifBlank { res.text }
                } else ""
                val entry = ly.anoma.hex.recordings.RecordingEntry(
                    id = id,
                    createdAtMs = System.currentTimeMillis(),
                    durationMs = durMs,
                    language = res?.language ?: "en",
                    detectedLanguage = res?.detectedLanguage,
                    confidence = res?.confidence ?: 0f,
                    packId = res?.packId ?: "en-es-it-pt",
                    audioPath = wavFile.absolutePath,
                    audioBytes = wavFile.length(),
                    transcript = formatted,
                    wordsJson = res?.wordsJson ?: "[]",
                    targetApp = "Imported Audio",
                    status = if (res != null) "completed" else "interrupted",
                    decodeMs = res?.decodeMs ?: 0L,
                    wordCount = res?.wordCount ?: 0
                )
                ly.anoma.hex.recordings.RecordingStore.upsert(applicationContext, entry)
                runOnUiThread { notice = "Transcribed imported audio (${res?.language?.uppercase() ?: "EN"})" }
            } else {
                runOnUiThread { notice = "Could not decode shared audio file" }
            }
        }.start()
    }

    private fun dictate() {
        when (phase) {
            SpeechPhase.Idle -> if (setup.mic) {
                transcript = ""
                liveUpdate = null
                isPaused = false
                capture.start(speech.options(null, targetApp = "Voice Note"))
            } else askForMic()
            SpeechPhase.Opening, SpeechPhase.Listening -> capture.finish()
            SpeechPhase.Transcribing -> Unit
        }
    }
    private fun go(target: Int) {
        val next = target.coerceIn(1, 3)
        if (page == 3 && next != 3) { capture.cancel(); transcript = "" }
        page = next
        prefs.edit().putInt("page", next).apply()
    }
    private fun refresh() {
        val id = imm.enabledInputMethodList.firstOrNull { it.packageName == packageName }?.id
        val selected = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted && prefs.getBoolean("asked", false)) prefs.edit().remove("asked").apply()
        setup = Setup(granted, id != null, id != null && id == selected,
            prefs.getBoolean("asked", false) && !granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO))
    }

    private fun askForMic() {
        if (setup.micNeedsSettings) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName)))
        else {
            prefs.edit().putBoolean("asked", true).apply()
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    override fun onResume() {
        super.onResume(); refresh(); Updates.appOpened(this)
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        refresh()
        if (enabling && page == 1) {
            enabling = false
            if (setup.enabled && !setup.chosen) window.decorView.postDelayed({
                if (hasWindowFocus() && page == 1 && !setup.chosen) imm.showInputMethodPicker()
            }, 300)
        }
    }
    override fun onDestroy() { capture.close(); contentResolver.unregisterContentObserver(changed); super.onDestroy() }
}

@Composable
internal fun HexTheme(content: @Composable () -> Unit) {
    val ink = colorResource(R.color.ink)
    val page = colorResource(R.color.page)
    val scheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
    MaterialTheme(typography = hexTypography, colorScheme = scheme.copy(primary = ink, onPrimary = page, surface = page,
        background = page, onSurface = ink, onBackground = ink, onSurfaceVariant = colorResource(R.color.quiet),
        surfaceVariant = colorResource(R.color.sheet), outline = colorResource(R.color.rule)), content = content)
}

@Composable
private fun SetupScreen(page: Int, setup: Setup, go: (Int) -> Unit, ask: () -> Unit, enable: () -> Unit, choose: () -> Unit,
                        model: ModelStore.State, download: () -> Unit, rowAction: () -> Unit,
                        language: PhoneLanguage) {
    val colors = MaterialTheme.colorScheme
    var text by remember(page) { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().fillMaxHeight().padding(horizontal = 24.dp)) {
                Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (page == 2) IconButton(onClick = { go(1) }) {
                        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), Modifier.size(22.dp))
                    } else {
                        Icon(painterResource(R.drawable.hex_mark), null, Modifier.size(24.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    }
                }
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                    if (page == 2) Practice(text, { text = it }, setup, choose, model)
                    else {
                        // Moves on by itself once the last step is done here, as iPhone Hex's setup does
                        // (not when Back returns to a page that was already done).
                        var wasReady by remember { mutableStateOf(setup.ready) }
                        LaunchedEffect(setup.ready) {
                            if (setup.ready && !wasReady) { delay(800); go(2) }
                            wasReady = setup.ready
                        }
                        Spacer(Modifier.height(20.dp))
                        OnDevice()
                        Spacer(Modifier.height(14.dp))
                        Heading(stringResource(R.string.setup_welcome_title))
                        Spacer(Modifier.height(24.dp))
                        Column(Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(16.dp))
                            .padding(horizontal = 16.dp)) {
                            SetupRow(stringResource(R.string.setup_microphone), stringResource(
                                if (setup.micNeedsSettings) R.string.setup_microphone_blocked else R.string.setup_microphone_note), setup.mic)
                            HorizontalDivider(color = colors.outline)
                            SetupRow(stringResource(R.string.setup_keyboard), stringResource(when {
                                setup.chosen -> R.string.setup_keyboard_chosen
                                setup.enabled -> R.string.setup_keyboard_enabled
                                else -> R.string.setup_keyboard_off
                            }), setup.chosen)
                            HorizontalDivider(color = colors.outline)
                            ModelRow(model, rowAction)
                            HorizontalDivider(color = colors.outline)
                            SetupRow(stringResource(R.string.setup_language), languageNote(language), false)
                        }
                        // Said before Android's own warning, which every keyboard gets, so it isn't a surprise.
                        if (setup.next == Next.Keyboard) Detail(stringResource(R.string.setup_keyboard_warning))
                        Spacer(Modifier.height(16.dp))
                    }
                }
                if (page == 2 && text.isBlank()) {
                    TextButton(onClick = { keyboard?.hide(); go(3) }, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.setup_skip))
                    }
                } else {
                    val next = setup.next
                    Button(onClick = {
                        if (page == 2) { keyboard?.hide(); go(3) }
                        else {
                            // The first tap starts the speech model's download, as Get started did.
                            download()
                            when (next) {
                                Next.Microphone, Next.MicrophoneSettings -> ask()
                                Next.Keyboard -> enable()
                                Next.Choose -> choose()
                                Next.Try -> go(2)
                            }
                        }
                    }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().height(52.dp)) {
                        Text(stringResource(if (page == 2) R.string.setup_done else next.label), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/** The try page: a field with Hex's keyboard up. A first dictation is confirmed, and when the smaller built-in model
 * wrote it (the download still running), that is said too, so its result isn't taken for Hex's own. */
@Composable
private fun Practice(text: String, change: (String) -> Unit, setup: Setup, choose: () -> Unit, model: ModelStore.State) {
    val keyboard = LocalSoftwareKeyboardController.current
    Spacer(Modifier.height(16.dp))
    Heading(stringResource(R.string.setup_try_title))
    Detail(stringResource(R.string.setup_try_detail))
    Spacer(Modifier.height(20.dp))
    val focus = remember { FocusRequester() }
    OutlinedTextField(value = text, onValueChange = change,
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        placeholder = { Text(stringResource(R.string.setup_try_hint)) }, minLines = 2, maxLines = 4,
        shape = RoundedCornerShape(12.dp), keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.None))
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) {
        if (windowFocused) { focus.requestFocus(); keyboard?.show() }
    }
    if (!setup.chosen) TextButton(onClick = choose) { Text(stringResource(R.string.setup_choose_hex)) }
    // The keyboard and this page share Hex's process: a dictation the keyboard put in since the page opened.
    val before = remember { lastDictation.value }
    val last by lastDictation.collectAsState()
    // Null until a dictation went in; then whether the smaller built-in model wrote it. The model is loaded for the
    // decode itself, so the download's state as the text goes in is the model that wrote it.
    var builtIn by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(last) {
        val dictation = last
        if (dictation != null && dictation !== before && dictation.place == DictationPlace.Keyboard && dictation.insertedMs != null)
            builtIn = model != ModelStore.State.Ready
    }
    val note = when {
        builtIn == true -> when (model) {
            is ModelStore.State.Loading -> stringResource(R.string.setup_try_built_in_loading, model.percent)
            ModelStore.State.Ready -> stringResource(R.string.setup_try_built_in_ready)
            else -> stringResource(R.string.setup_try_built_in)
        }
        builtIn == false -> null
        model is ModelStore.State.Loading -> stringResource(R.string.setup_try_model_loading, model.percent)
        model is ModelStore.State.Retry || model == ModelStore.State.WaitingForWifi -> modelStatus(model)
        else -> null
    }
    if (builtIn != null) {
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.setup_try_done), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
    }
    if (note != null) Detail(note)
}

@Composable private fun Heading(text: String) = Text(text, fontSize = 34.sp, lineHeight = 39.sp,
    letterSpacing = (-1).sp, fontWeight = FontWeight.SemiBold)

@Composable private fun Detail(text: String) {
    Spacer(Modifier.height(10.dp))
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun SetupRow(title: String, note: String, ready: Boolean) {
    Row(Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(note, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (ready) Text(stringResource(R.string.setup_ready), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 12.dp))
    }
}

/** "100% on device", as the welcome page had it. */
@Composable private fun OnDevice() {
    Row(Modifier.height(28.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(50))
        .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_lock), null, Modifier.size(13.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.setup_on_device), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** The language row's line: what Automatic dictates in and why, or the language chosen in Settings. */
@Composable private fun languageNote(language: PhoneLanguage): String {
    val spoken = language.spoken.label
    val others = language.others.map { it.label }
    return when {
        // Listening, Automatic chooses among these as you speak, as Settings and the Hex menu list them.
        language.listensAmong.isNotEmpty() -> language.listensAmong.joinToString(stringResource(R.string.language_list_separator)) { it.label }
        !language.automatic -> spoken
        language.unsupported != null -> stringResource(R.string.setup_language_unsupported, spoken, language.unsupported)
        others.size >= 2 -> stringResource(R.string.setup_language_first, spoken, stringResource(R.string.setup_language_or, others[0], others[1]))
        others.size == 1 -> stringResource(R.string.setup_language_first, spoken, others[0])
        else -> stringResource(R.string.setup_language_phone, spoken)
    }
}

/** The speech model's state in a few words, the same in setup and in Dictation. */
@Composable internal fun modelStatus(state: ModelStore.State) = when (state) {
    ModelStore.State.Ready -> stringResource(R.string.model_ready)
    ModelStore.State.Available -> stringResource(R.string.model_available)
    is ModelStore.State.Retry -> stringResource(when (state.problem) {
        ModelStore.Problem.Connection -> R.string.model_no_connection
        ModelStore.Problem.Space -> R.string.model_no_space
        ModelStore.Problem.Server -> R.string.model_stopped
    })
    is ModelStore.State.Loading -> stringResource(R.string.model_loading, state.percent)
    ModelStore.State.WaitingForWifi -> stringResource(R.string.model_waiting_wifi)
}
internal fun modelAction(state: ModelStore.State) = when (state) {
    ModelStore.State.Available -> R.string.model_download
    is ModelStore.State.Retry -> R.string.model_try_again
    ModelStore.State.WaitingForWifi -> R.string.model_use_mobile_data
    else -> null
}

@Composable private fun ModelRow(state: ModelStore.State, download: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 54.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.model_title), fontWeight = FontWeight.Medium)
                Text(if (state == ModelStore.State.Available) stringResource(R.string.setup_model_size) else modelStatus(state),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            // Setup's first tap starts the download; the row keeps Try again and, waiting for Wi-Fi, Use mobile data.
            if (state != ModelStore.State.Available) modelAction(state)?.let { TextButton(onClick = download) { Text(stringResource(it)) } }
        }
        if (state is ModelStore.State.Loading) LinearProgressIndicator(progress = { state.percent / 100f },
            modifier = Modifier.fillMaxWidth(), trackColor = MaterialTheme.colorScheme.outline)
    }
}
