package ly.anoma.hex.recordings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ly.anoma.hex.speech.BloodCoreNative
import ly.anoma.hex.speech.DictationLanguage
import ly.anoma.hex.speech.LiveDictationUpdate
import ly.anoma.hex.speech.SpeechPhase
import ly.anoma.hex.speech.SpeechPreferences
import ly.anoma.hex.speech.SpokenText
import ly.anoma.hex.speech.TinyAsrEngine
import ly.anoma.hex.speech.TinyAsrPackManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun RecordingsHubScreen(
    phase: SpeechPhase,
    live: LiveDictationUpdate?,
    notice: String?,
    onToggleRecord: () -> Unit,
    onTogglePause: () -> Unit,
    isPaused: Boolean,
    onCancelRecord: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by RecordingStore.entries.collectAsState()
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var busyRecoverId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { RecordingStore.refresh(context) }
    }

    val selected = remember(entries, selectedId) { entries.firstOrNull { it.id == selectedId } }
    BackHandler(selected != null) { selectedId = null }
    if (selected != null) {
        RecordingDetailScreen(
            entry = selected,
            onBack = { selectedId = null },
            onDelete = {
                RecordingStore.delete(context, selected.id)
                selectedId = null
            },
            onRetranscribe = { langCode ->
                scope.launch {
                    busyRecoverId = selected.id
                    val res = withContext(Dispatchers.IO) {
                        TinyAsrEngine.transcribeWavFile(context, selected.audioFile, langCode)
                    }
                    if (res != null) {
                        val lang = DictationLanguage.matching(res.language)
                        val base = SpeechPreferences(context).options(null)
                        val opts = if (lang != null) base.writtenIn(lang) else base
                        val formatted = SpokenText.format(res.text, opts).ifBlank { res.text }
                        val nextStatus = if (selected.status == "interrupted") "recovered" else "completed"
                        RecordingStore.upsert(
                            context,
                            selected.copy(
                                language = res.language,
                                detectedLanguage = res.detectedLanguage,
                                confidence = res.confidence,
                                packId = res.packId,
                                transcript = formatted,
                                wordsJson = res.wordsJson,
                                status = nextStatus,
                                decodeMs = res.decodeMs,
                                wordCount = res.wordCount
                            )
                        )
                        Toast.makeText(context, "Re-transcribed in ${res.language.uppercase()} (${res.decodeMs} ms)", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "Could not transcribe audio file", Toast.LENGTH_SHORT).show()
                    }
                    busyRecoverId = null
                }
            },
            isTranscribing = busyRecoverId == selected.id
        )
        return
    }

    val stats = remember(entries) { RecordingStore.stats(entries) }
    val filtered = remember(entries, query, filter) {
        val base = when (filter) {
            "Starred" -> entries.filter { it.starred }
            "English" -> entries.filter { it.language.startsWith("en", ignoreCase = true) }
            "Hindi" -> entries.filter { it.language.startsWith("hi", ignoreCase = true) || it.language == "mr" || it.language == "ur" }
            "Malayalam" -> entries.filter { it.language.startsWith("ml", ignoreCase = true) }
            "Interrupted" -> entries.filter { it.status == "interrupted" }
            else -> entries
        }
        RecordingStore.search(base, query)
    }

    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Recordings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Telegram TinyASR · Blood Core v${BloodCoreNative.version() / 100}.${BloodCoreNative.version() % 100}",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = colors.surfaceVariant
                ) {
                    Text(
                        "${stats.totalRecordings} saved",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            // Wispr Flow-style analytics strip
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatChip(Modifier.weight(1f), "${stats.totalWords}", "Words")
                StatChip(Modifier.weight(1f), if (stats.avgWpm > 0) "${stats.avgWpm}" else "—", "Avg WPM")
                StatChip(Modifier.weight(1f), "${stats.estimatedMinutesSaved}m", "Saved")
                StatChip(Modifier.weight(1f), formatMb(stats.totalAudioBytes), "Audio")
            }

            // Live dictation status card when recording inside app
            if (phase != SpeechPhase.Idle) {
                Spacer(Modifier.height(12.dp))
                LiveDictationCard(
                    phase = phase,
                    live = live,
                    isPaused = isPaused,
                    onTogglePause = onTogglePause,
                    onStop = onToggleRecord,
                    onCancel = onCancelRecord
                )
            } else if (!notice.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(notice, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }

            // Interrupted / crash-recovery banner
            val interrupted = entries.filter { it.status == "interrupted" }
            if (interrupted.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color(0x22FF9800),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${interrupted.size} interrupted recording(s) preserved on disk",
                                fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                "WAV headers repaired by Blood Core. Tap Recover to transcribe.",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                        TextButton(
                            enabled = busyRecoverId == null,
                            onClick = {
                                val target = interrupted.first()
                                scope.launch {
                                    busyRecoverId = target.id
                                    val res = withContext(Dispatchers.IO) {
                                        TinyAsrEngine.transcribeWavFile(context, target.audioFile, null)
                                    }
                                    if (res != null) {
                                        val lang = DictationLanguage.matching(res.language)
                                        val base = SpeechPreferences(context).options(null)
                                        val opts = if (lang != null) base.writtenIn(lang) else base
                                        val formatted = SpokenText.format(res.text, opts).ifBlank { res.text }
                                        RecordingStore.upsert(
                                            context,
                                            target.copy(
                                                language = res.language,
                                                detectedLanguage = res.detectedLanguage,
                                                confidence = res.confidence,
                                                packId = res.packId,
                                                transcript = formatted,
                                                wordsJson = res.wordsJson,
                                                status = "recovered",
                                                decodeMs = res.decodeMs,
                                                wordCount = res.wordCount
                                            )
                                        )
                                        Toast.makeText(context, "Recovered recording (${res.language.uppercase()})", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, "Could not recover audio file", Toast.LENGTH_SHORT).show()
                                    }
                                    busyRecoverId = null
                                }
                            }
                        ) {
                            Text(if (busyRecoverId != null) "Recovering…" else "Recover")
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Blood-powered instant search bar
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search transcripts, apps, languages…") },
                singleLine = true,
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        TextButton(
                            onClick = { query = "" },
                            modifier = Modifier.semantics { contentDescription = "Clear search" }
                        ) { Text("✕") }
                    }
                } else null,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(8.dp))

            // Filter pills
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("All", "English", "Hindi", "Malayalam", "Starred", "Interrupted").forEach { label ->
                    FilterChip(
                        selected = filter == label,
                        onClick = { filter = label },
                        label = { Text(label) }
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            if (filtered.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            if (entries.isEmpty()) "No recordings yet" else "No matching recordings",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Dictate with Blood Hex keyboard or tap Record below.\nAll audio + timestamps stay 100% offline on this device.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        RecordingCard(
                            entry = entry,
                            onClick = { selectedId = entry.id },
                            onCopy = { copyText(context, entry.transcript) },
                            onShareAudio = { shareAudio(context, entry) },
                            onToggleStar = { RecordingStore.toggleStar(context, entry.id) }
                        )
                    }
                }
            }
        }

        // Show Quick Record FAB only when idle (while active, LiveDictationCard owns Pause/Finish/Cancel unambiguously)
        if (phase == SpeechPhase.Idle) {
            ExtendedFloatingActionButton(
                onClick = onToggleRecord,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                containerColor = colors.primary,
                contentColor = colors.onPrimary
            ) {
                Text("Record Note", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun StatChip(modifier: Modifier, value: String, label: String) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(value, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1)
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LiveDictationCard(
    phase: SpeechPhase,
    live: LiveDictationUpdate?,
    isPaused: Boolean,
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).clip(CircleShape)
                        .background(if (isPaused) Color(0xFFFFA000) else Color(0xFFE53935))
                )
                Spacer(Modifier.width(8.dp))
                val clock = BloodCoreNative.formatClockTime((live?.elapsedMs ?: 0L) / 1000.0)
                Text(
                    when {
                        phase == SpeechPhase.Transcribing -> "Finalizing with TinyASR + TinyPar…"
                        phase == SpeechPhase.Opening -> "Opening microphone…"
                        isPaused -> "Paused · $clock"
                        else -> "Recording durably · $clock · ${live?.languageLabel ?: "TINYASR"}"
                    },
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
            }
            if (!live?.previewText.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(live!!.previewText, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (phase == SpeechPhase.Listening) {
                    OutlinedButton(onClick = onTogglePause) { Text(if (isPaused) "Resume" else "Pause") }
                    Button(onClick = onStop) { Text("Finish & Save") }
                }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun RecordingCard(
    entry: RecordingEntry,
    onClick: () -> Unit,
    onCopy: () -> Unit,
    onShareAudio: () -> Unit,
    onToggleStar: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceVariant,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    formatTimestamp(entry.createdAtMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(6.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BadgePill(entry.language.uppercase())
                    BadgePill(BloodCoreNative.formatClockTime(entry.durationMs / 1000.0))
                    if (entry.targetApp.isNotBlank()) {
                        BadgePill(entry.targetApp)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = entry.transcript.ifBlank {
                    if (entry.status == "interrupted") "(Interrupted audio preserved — tap to recover & transcribe)"
                    else "(No speech transcript)"
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${entry.wordCount} words · ${formatMb(entry.audioBytes)}" +
                        if (entry.rtfSpeed > 0.5) " · ${"%.0f".format(entry.rtfSpeed)}× speed" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onToggleStar,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier.semantics {
                        contentDescription = if (entry.starred) "Remove star" else "Star recording"
                    }
                ) {
                    Text(if (entry.starred) "★" else "☆", fontSize = 16.sp)
                }
                TextButton(onClick = onCopy, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Copy") }
                TextButton(onClick = onShareAudio, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("Share") }
            }
        }
    }
}

@Composable
private fun BadgePill(text: String) {
    Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.background) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
private fun RecordingDetailScreen(
    entry: RecordingEntry,
    onBack: () -> Unit,
    onDelete: () -> Unit,
    onRetranscribe: (String?) -> Unit,
    isTranscribing: Boolean
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val colors = MaterialTheme.colorScheme
    var showTimestamps by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember(entry.transcript) { mutableStateOf(entry.transcript) }
    var showLangPicker by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    // Memoize expensive JSON / Blood FFI timestamp parsing so 150ms audio ticks never stall Main thread
    val parsedWords = remember(entry.id, entry.wordsJson) { entry.words }
    val timedLines = remember(entry.id, entry.wordsJson, entry.transcript) {
        RecordingStore.exportTimestampedTxt(entry).lines().map { it to parseLineSeconds(it) }
    }

    // Audio playback state
    var playing by remember { mutableStateOf(false) }
    var isScrubbing by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember(entry.durationMs) { mutableLongStateOf(entry.durationMs.coerceAtLeast(1L)) }
    var speed by remember { mutableFloatStateOf(1.0f) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(entry.audioPath) {
        onDispose {
            runCatching { player?.stop(); player?.release() }
            player = null
            playing = false
        }
    }

    DisposableEffect(lifecycleOwner, player) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && playing) {
                runCatching { player?.pause() }
                playing = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(playing, isScrubbing) {
        while (playing) {
            if (!isScrubbing) {
                player?.let { p ->
                    runCatching {
                        if (p.isPlaying) {
                            positionMs = p.currentPosition.toLong()
                            durationMs = p.duration.toLong().coerceAtLeast(1L)
                        } else {
                            playing = false
                        }
                    }
                }
            }
            delay(150)
        }
    }

    fun ensurePlayer(): MediaPlayer? {
        if (player != null) return player
        if (!entry.audioFile.isFile || entry.audioFile.length() <= 44L) {
            Toast.makeText(context, "Audio file missing or empty", Toast.LENGTH_SHORT).show()
            return null
        }
        return runCatching {
            MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(entry.audioPath)
                prepare()
                durationMs = duration.toLong().coerceAtLeast(1L)
                setOnCompletionListener {
                    playing = false
                    positionMs = 0L
                    runCatching { seekTo(0) }
                }
                player = this
            }
        }.onFailure {
            Toast.makeText(context, "Could not open audio file", Toast.LENGTH_SHORT).show()
        }.getOrNull()
    }

    fun seekToMs(ms: Long) {
        val p = ensurePlayer() ?: return
        runCatching {
            val clamped = ms.toInt().coerceIn(0, p.duration)
            p.seekTo(clamped)
            positionMs = clamped.toLong()
            if (!p.isPlaying) {
                p.playbackParams = p.playbackParams.setSpeed(speed)
                p.start()
                playing = true
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = onBack,
                modifier = Modifier.semantics { contentDescription = "Back to recordings" }
            ) { Text("← Back") }
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = { RecordingStore.toggleStar(context, entry.id) },
                modifier = Modifier.semantics {
                    contentDescription = if (entry.starred) "Remove star" else "Star recording"
                }
            ) {
                Text(if (entry.starred) "★ Starred" else "☆ Star")
            }
            TextButton(onClick = { showDeleteConfirm = true }) { Text("Delete", color = Color(0xFFD32F2F)) }
        }

        Text(formatTimestamp(entry.createdAtMs), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            BadgePill("Lang: ${entry.language.uppercase()}")
            BadgePill("Pack: ${entry.packId}")
            if (entry.targetApp.isNotBlank()) BadgePill(entry.targetApp)
            if (entry.rtfSpeed > 0.5) BadgePill("${"%.0f".format(entry.rtfSpeed)}× realtime")
        }

        Spacer(Modifier.height(14.dp))

        // Built-in Audio Player card
        Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            val p = ensurePlayer() ?: return@Button
                            if (playing) {
                                runCatching { p.pause() }
                                playing = false
                            } else {
                                runCatching {
                                    val target = positionMs.toInt().coerceIn(0, p.duration)
                                    p.seekTo(target)
                                    p.playbackParams = p.playbackParams.setSpeed(speed)
                                    p.start()
                                    playing = true
                                }
                            }
                        }
                    ) {
                        Text(if (playing) "Pause" else "Play Audio")
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "${BloodCoreNative.formatClockTime(positionMs / 1000.0)} / ${BloodCoreNative.formatClockTime(durationMs / 1000.0)}",
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            speed = when (speed) {
                                1.0f -> 1.5f
                                1.5f -> 2.0f
                                else -> 1.0f
                            }
                            player?.let { p -> runCatching { if (p.isPlaying) p.playbackParams = p.playbackParams.setSpeed(speed) } }
                        }
                    ) {
                        Text("${speed}×")
                    }
                }
                Slider(
                    value = (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f),
                    onValueChange = { frac ->
                        isScrubbing = true
                        positionMs = (frac * durationMs).toLong()
                    },
                    onValueChangeFinished = {
                        player?.let { p -> runCatching { p.seekTo(positionMs.toInt().coerceIn(0, p.duration)) } }
                        isScrubbing = false
                    },
                    modifier = Modifier.semantics { contentDescription = "Audio playback position" }
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Share & Export actions (Wispr Flow style)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilledTonalButton(onClick = { copyText(context, entry.transcript) }) { Text("Copy Text") }
            FilledTonalButton(onClick = { shareText(context, entry.transcript) }) { Text("Share Text") }
            FilledTonalButton(onClick = { shareAudio(context, entry) }) { Text("Share Audio (.wav)") }
            FilledTonalButton(onClick = { shareSrt(context, entry) }) { Text("Export .SRT") }
            FilledTonalButton(onClick = { showLangPicker = true }, enabled = !isTranscribing) {
                Text(if (isTranscribing) "Transcribing…" else "Re-transcribe")
            }
        }

        Spacer(Modifier.height(12.dp))

        // View mode toggle: Transcript vs Timestamps vs Edit
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !showTimestamps && !editing, onClick = { showTimestamps = false; editing = false }, label = { Text("Transcript") })
            FilterChip(selected = showTimestamps && !editing, onClick = { showTimestamps = true; editing = false }, label = { Text("Word Timestamps") })
            FilterChip(selected = editing, onClick = { editing = !editing }, label = { Text("Edit") })
        }

        Spacer(Modifier.height(10.dp))

        Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                when {
                    editing -> {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp)
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = {
                            RecordingStore.updateTranscript(context, entry.id, draft)
                            editing = false
                        }) { Text("Save Transcript") }
                    }
                    showTimestamps -> {
                        if (parsedWords.isEmpty()) {
                            val fallback = timedLines.joinToString("\n") { it.first }
                            Text(fallback.ifBlank { "(No word timestamps)" }, style = MaterialTheme.typography.bodyMedium)
                        } else {
                            Text(
                                "Tap any line to jump audio playback:",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                            Spacer(Modifier.height(6.dp))
                            timedLines.forEach { (line, sec) ->
                                Text(
                                    line,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable { if (sec != null) seekToMs((sec * 1000).toLong()) }
                                        .padding(vertical = 4.dp)
                                )
                            }
                        }
                    }
                    else -> {
                        Text(
                            entry.transcript.ifBlank { "(No transcript yet — tap Re-transcribe above)" },
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // File Inspector card
        Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Recording File Inspector", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Text("ID: ${entry.id}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Text("File: ${entry.audioPath}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                Text("Format: 16 kHz · Mono · PCM 16-bit WAV · ${formatMb(entry.audioBytes)}", style = MaterialTheme.typography.bodySmall)
                Text("Words: ${entry.wordCount} · Decode: ${entry.decodeMs} ms · Status: ${entry.status}", style = MaterialTheme.typography.bodySmall)
            }
        }

        Spacer(Modifier.height(28.dp))
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete recording?") },
            text = { Text("This permanently deletes both the audio file and its transcript from this device.") },
            confirmButton = {
                TextButton(onClick = { showDeleteConfirm = false; onDelete() }) {
                    Text("Delete", color = Color(0xFFD32F2F))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }

    if (showLangPicker) {
        val installedPacks = remember { TinyAsrPackManager.installedPackIds(context).toSet() }
        val availableLangs = remember(installedPacks) {
            DictationLanguage.entries.filter { it.packId in installedPacks }
        }
        AlertDialog(
            onDismissRequest = { showLangPicker = false },
            title = { Text("Re-transcribe with TinyASR") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TextButton(
                        onClick = { showLangPicker = false; onRetranscribe(null) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Auto-detect (TinyLID)", fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth())
                    }
                    HorizontalDivider(color = colors.outline)
                    availableLangs.forEach { lang ->
                        TextButton(
                            onClick = { showLangPicker = false; onRetranscribe(lang.code) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(lang.label, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showLangPicker = false }) { Text("Close") } }
        )
    }
}

private fun parseLineSeconds(line: String): Double? {
    val m = Regex("""^\[(\d+):(\d+)(?::(\d+))?]""").find(line) ?: return null
    val a = m.groupValues[1].toDoubleOrNull() ?: return null
    val b = m.groupValues[2].toDoubleOrNull() ?: return null
    val c = m.groupValues[3].toDoubleOrNull()
    return if (c != null) a * 3600 + b * 60 + c else a * 60 + b
}

private fun copyText(context: Context, text: String) {
    if (text.isBlank()) {
        Toast.makeText(context, "No transcript to copy", Toast.LENGTH_SHORT).show()
        return
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Blood Hex Transcript", text))
    Toast.makeText(context, "Transcript copied", Toast.LENGTH_SHORT).show()
}

private fun shareText(context: Context, text: String) {
    if (text.isBlank()) {
        Toast.makeText(context, "No transcript to share", Toast.LENGTH_SHORT).show()
        return
    }
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(i, "Share Transcript"))
}

private fun shareAudio(context: Context, entry: RecordingEntry) {
    val uri = RecordingStore.shareUriForAudio(context, entry)
    if (uri == null) {
        Toast.makeText(context, "Audio file not found", Toast.LENGTH_SHORT).show()
        return
    }
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "audio/wav"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_TEXT, entry.transcript)
        clipData = ClipData.newRawUri("Audio Recording", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(i, "Share Audio Recording"))
}

private fun shareSrt(context: Context, entry: RecordingEntry) {
    val srt = RecordingStore.exportSrt(entry)
    if (srt.isBlank()) {
        Toast.makeText(context, "No word timestamps available for SRT export", Toast.LENGTH_SHORT).show()
        return
    }
    val uri = RecordingStore.exportTextFileUri(context, "${entry.id}.srt", srt)
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("SRT Subtitles", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(i, "Export SRT Subtitles"))
}

private fun formatTimestamp(ms: Long): String =
    SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(ms))

private fun formatMb(bytes: Long): String = when {
    bytes >= 1_000_000L -> "${"%.1f".format(bytes / 1_000_000.0)} MB"
    bytes >= 1_000L -> "${bytes / 1_000L} KB"
    else -> "$bytes B"
}
