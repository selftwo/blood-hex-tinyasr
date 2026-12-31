package ly.anoma.hex.speech

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun LanguagesScreen(speech: SpeechPreferences) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var search by remember { mutableStateOf("") }
    var prefRev by remember { mutableIntStateOf(0) }
    var totalBytes by remember { mutableLongStateOf(0L) }
    var packToRemove by remember { mutableStateOf<TinyAsrPack?>(null) }

    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("speech", Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> prefRev++ }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val autoDetect = remember(prefRev) { speech.listenForLanguage }
    val saveRecs = remember(prefRev) { speech.saveRecordings }

    suspend fun refreshTotalBytes() {
        totalBytes = withContext(Dispatchers.IO) { TinyAsrPackManager.totalInstalledBytes(context) }
    }

    LaunchedEffect(Unit) {
        TinyAsrPackManager.warmupAsync(context)
        refreshTotalBytes()
    }

    val filteredPacks = remember(search) {
        val q = search.trim().lowercase()
        if (q.isEmpty()) TinyAsrCatalog.packs
        else TinyAsrCatalog.packs.filter { p ->
            p.label.lowercase().contains(q) ||
                p.id.lowercase().contains(q) ||
                p.group.lowercase().contains(q) ||
                p.languages.any { it.lowercase().contains(q) }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(12.dp))
        Text("TinyASR Languages", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "English, Hindi & Malayalam pre-installed offline · 100% on-device · ${"%.0f".format(totalBytes / 1_000_000.0)} MB on disk",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))

        Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-detect spoken language (TinyLID)", fontWeight = FontWeight.SemiBold)
                        Text("Automatically switches between English, Hindi & installed packs", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Switch(checked = autoDetect, onCheckedChange = { speech.listenForLanguage = it })
                }
                HorizontalDivider(color = colors.outline)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Save all dictations & audio files", fontWeight = FontWeight.SemiBold)
                        Text("Wispr Flow history with timestamps & crash durability", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Switch(checked = saveRecs, onCheckedChange = { speech.saveRecordings = it })
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            placeholder = { Text("Search 75 languages (Hindi, Tamil, Spanish, Arabic…)") },
            singleLine = true,
            trailingIcon = if (search.isNotEmpty()) {
                {
                    TextButton(
                        onClick = { search = "" },
                        modifier = Modifier.semantics { contentDescription = "Clear search" }
                    ) { Text("✕") }
                }
            } else null,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(10.dp))

        if (filteredPacks.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "No language packs match \"$search\"",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filteredPacks, key = { it.id }) { pack ->
                    val state by TinyAsrPackManager.stateFlow(context, pack.id).collectAsState()
                    LaunchedEffect(state) {
                        if (state is PackInstallState.Ready || state is PackInstallState.Available) {
                            refreshTotalBytes()
                        }
                    }
                    PackRow(
                        pack = pack,
                        state = state,
                        onDownload = { TinyAsrPackManager.downloadPack(context, pack.id) },
                        onDelete = { packToRemove = pack }
                    )
                }
            }
        }
    }

    packToRemove?.let { target ->
        AlertDialog(
            onDismissRequest = { packToRemove = null },
            title = { Text("Remove ${target.label}?") },
            text = { Text("This deletes the ${target.sizeMb} MB offline model from your device. You can re-download it anytime.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        packToRemove = null
                        TinyAsrEngine.unloadPackIfActive(target.id)
                        if (speech.language?.packId == target.id) {
                            speech.language = null
                        }
                        TinyAsrPackManager.deletePack(context, target.id)
                    }
                ) { Text("Remove", color = Color(0xFFD32F2F)) }
            },
            dismissButton = {
                TextButton(onClick = { packToRemove = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun PackRow(
    pack: TinyAsrPack,
    state: PackInstallState,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(pack.label, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${pack.group} · ${pack.sizeMb} MB · ${pack.languages.joinToString(", ")}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                    if (state is PackInstallState.Failed) {
                        Text(state.reason, style = MaterialTheme.typography.labelSmall, color = Color(0xFFD32F2F))
                    }
                }
                Spacer(Modifier.width(8.dp))
                when (state) {
                    is PackInstallState.Ready -> {
                        if (pack.prebundled) {
                            Surface(shape = RoundedCornerShape(10.dp), color = Color(0x222E7D32)) {
                                Text(
                                    "Bundled",
                                    color = Color(0xFF2E7D32),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        } else {
                            OutlinedButton(onClick = onDelete) { Text("Remove") }
                        }
                    }
                    is PackInstallState.Installing -> {
                        Text("${state.percent}%", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge)
                    }
                    is PackInstallState.Available, is PackInstallState.Failed -> {
                        Button(onClick = onDownload) { Text("Get") }
                    }
                }
            }
            if (state is PackInstallState.Installing) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { (state.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}
