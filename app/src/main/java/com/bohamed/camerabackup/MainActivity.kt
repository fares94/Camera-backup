package com.bohamed.camerabackup

import android.Manifest
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import org.json.JSONArray
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val thumbnails = ThumbnailCache()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        thumbnails.evictAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { CameraApp(this, thumbnails) }
    }
}
private val Green = Color(0xFF27834D)
private fun sizeStr(n: Long?): String {
    if (n == null) return "Unavailable"
    return when {
        n >= 1_000_000_000 -> String.format(Locale.US, "%.2f GB", n / 1e9)
        n >= 1_000_000 -> String.format(Locale.US, "%.1f MB", n / 1e6)
        n >= 1000 -> String.format(Locale.US, "%.1f KB", n / 1e3)
        else -> "$n B"
    }
}
private fun dateStr(n: Long) = if (n > 0) DateFormat.getDateTimeInstance().format(Date(n)) else "Never"
private fun permissions(video: Boolean): Array<String> {
    val p = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= 33) {
        p += Manifest.permission.READ_MEDIA_IMAGES
        if (video) p += Manifest.permission.READ_MEDIA_VIDEO
        p += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 34) p += Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
    } else p += Manifest.permission.READ_EXTERNAL_STORAGE
    p += Manifest.permission.ACCESS_MEDIA_LOCATION
    return p.toTypedArray()
}
fun mediaGranted(c: Context, video: Boolean): Boolean = permissions(video).filter { it != Manifest.permission.POST_NOTIFICATIONS && it != Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED }.all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CameraApp(activity: MainActivity, thumbnails: ThumbnailCache) {
    val ctx = LocalContext.current
    val e = remember { BackupEngine(ctx) }
    val prefs = e.prefs
    val scope = rememberCoroutineScope()
    var theme by remember { mutableStateOf(prefs.getString("theme", "Follow system")!!) }
    var videos by remember { mutableStateOf(prefs.getBoolean("videos", false)) }
    var screenshots by remember { mutableStateOf(prefs.getBoolean("screenshots", false)) }
    var organize by remember { mutableStateOf(prefs.getBoolean("organize", true)) }
    var auto by remember { mutableStateOf(prefs.getBoolean("auto", true)) }
    var reminder by remember { mutableIntStateOf(prefs.getInt("reminder", 0)) }
    var foreground by remember { mutableStateOf(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var screen by rememberSaveable { mutableStateOf("home") }
    var drive by remember { mutableStateOf<Drive?>(null) }
    var stats by remember { mutableStateOf<Stats?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var driveRefresh by remember { mutableIntStateOf(-1) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingBackup by rememberSaveable { mutableStateOf<ArrayList<Uri>?>(null) }
    var files by remember { mutableStateOf(emptyList<Media>()) }
    var verified by remember { mutableStateOf(emptyList<Verified>()) }
    var selected by remember { mutableStateOf(emptySet<Uri>()) }
    var deletionRequested by rememberSaveable { mutableStateOf(arrayListOf<Uri>()) }
    val busy by Transfer.busy.collectAsState()
    var autoSeen by rememberSaveable { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refresh++ }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            try {
                withContext(Dispatchers.IO) { e.authorize(uri) }
                autoSeen = null
                refresh++
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                error = ex.message
            }
        }
    }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        scope.launch {
            val remaining = withContext(Dispatchers.IO) { runCatching { e.phone(true).map { it.uri }.toSet() }.getOrNull() }
            error = if (result.resultCode != Activity.RESULT_OK) "Deletion cancelled." else if (remaining == null) "Deletion result could not be verified." else "${deletionRequested.count { it !in remaining }} of ${deletionRequested.size} selected files deleted."
            deletionRequested = arrayListOf(); screen = "home"; refresh++
        }
    }
    fun start(mode: String, approved: Boolean = false, documents: List<Uri> = emptyList()) {
        if (busy || loading) return
        if (drive == null) {
            if (mode == "manual") error = "Connect and select a writable USB drive."
            return
        }
        val backup = mode == "sync" || mode == "manual"
        if (backup && drive?.writable != true) { error = "The selected USB drive is read-only."; return }
        if (mode != "manual" && !mediaGranted(ctx, videos || mode != "sync")) { permission.launch(permissions(videos || mode != "sync")); return }
        if (backup && battery(ctx) in 0..29 && !approved) { pendingBackup = ArrayList(documents); return }
        val request = Intent(ctx, TransferService::class.java).putExtra("mode", mode).putExtra("approved", approved)
        if (documents.isNotEmpty()) {
            request.clipData = ClipData.newRawUri("Selected files", documents.first()).apply {
                documents.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            request.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        screen = "progress"
        runCatching { ctx.startForegroundService(request) }.onFailure { error = it.message; screen = "home" }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) start("manual", documents = uris.distinct())
    }
    fun browse(delete: Boolean) {
        if (!mediaGranted(ctx, true)) { permission.launch(permissions(true)); return }
        screen = if (delete) "delete" else "restore"
    }
    LaunchedEffect(screen) {
        if (screen != "delete" && screen != "restore") return@LaunchedEffect
        loading = true
        files = emptyList()
        selected = emptySet()
        thumbnails.evictAll()
        try {
            if (screen == "delete") {
                verified = withContext(Dispatchers.IO) { e.eligible(true) { ensureActive() } }
                files = verified.map { it.phone }
            } else {
                files = withContext(Dispatchers.IO) { e.usb(checkpoint = { ensureActive() }) }
            }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            error = ex.message
            screen = "home"
        } finally {
            loading = false
        }
    }
    LaunchedEffect(Unit) {
        if (!mediaGranted(ctx, videos)) permission.launch(permissions(videos))
        withContext(Dispatchers.IO) { scheduleReminder(ctx) }
    }
    DisposableEffect(activity) {
        val storage = activity.getSystemService(StorageManager::class.java)
        val volumes = object : StorageManager.StorageVolumeCallback() {
            override fun onStateChanged(volume: StorageVolume) {
                if (volume.isRemovable) refresh++
            }
        }
        val lifecycle = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    foreground = true
                    refresh++
                }
                Lifecycle.Event.ON_PAUSE -> foreground = false
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(lifecycle)
        storage.registerStorageVolumeCallback(activity.mainExecutor, volumes)
        onDispose {
            storage.unregisterStorageVolumeCallback(volumes)
            activity.lifecycle.removeObserver(lifecycle)
        }
    }
    LaunchedEffect(refresh, foreground, busy) {
        if (!foreground || busy) return@LaunchedEffect
        drive = withContext(Dispatchers.IO) {
            runCatching { e.selectConnected() }.getOrNull()
        }
        driveRefresh = refresh
        if (drive == null) autoSeen = null
    }
    LaunchedEffect(refresh, driveRefresh, drive, screen, videos, screenshots, foreground, auto, busy) {
        val target = drive
        if (!foreground || busy || driveRefresh != refresh || screen != "home" || target == null || !mediaGranted(ctx, videos)) {
            stats = null
            return@LaunchedEffect
        }
        if (auto && target.writable && autoSeen != e.tree.toString()) {
            autoSeen = e.tree.toString()
            if (battery(ctx) !in 0..29) { start("sync"); return@LaunchedEffect }
            pendingBackup = arrayListOf()
        }
        stats = null
        stats = withContext(Dispatchers.IO) {
            try {
                e.stats { ensureActive() }
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                null
            }
        }
    }
    BackHandler(screen != "home") { screen = "home" }
    val dark = theme == "Dark" || (theme == "Follow system" && isSystemInDarkTheme())
    SideEffect { (ctx as? Activity)?.window?.let { w -> androidx.core.view.WindowCompat.getInsetsController(w, w.decorView).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark } } }
    val colors = if (dark) darkColorScheme(primary = Color(0xFFDFE8E1), onPrimary = Color(0xFF161A17), background = Color(0xFF101311), surface = Color(0xFF171B18), outline = Color(0xFF444C46)) else lightColorScheme(primary = Color(0xFF19231C), onPrimary = Color.White, background = Color(0xFFF8F9F8), surface = Color.White, outline = Color(0xFFD5DBD6))
    MaterialTheme(colorScheme = colors) {
        Scaffold(topBar = {
            TopAppBar(title = { Text(when(screen) { "home" -> "Camera Backup"; "settings" -> "Settings"; "history" -> "Backup history"; "delete" -> "Free up storage"; "restore" -> "Restore"; else -> "Transfer" }, fontWeight = FontWeight.SemiBold) },
                navigationIcon = { if (screen != "home") IconButton(onClick = { screen = "home" }) { Text("‹", fontSize = 34.sp) } },
                actions = { if (screen == "home") { IconButton(onClick = { screen = "history" }) { Text("◷", fontSize = 26.sp) }; IconButton(onClick = { screen = "settings" }) { Icon(Icons.Default.Settings, contentDescription = "Settings") } } })
        }) { insets ->
            val mod = Modifier.padding(insets).fillMaxSize().padding(horizontal = 16.dp)
            when (screen) {
                "home" -> LazyColumn(mod, verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 22.dp)) {
                    item {
                        Panel {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("▣", fontSize = 28.sp, modifier = Modifier.padding(end = 12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(drive?.name ?: "USB drive", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(if (drive != null) "● Connected" else "○ Disconnected", color = if (drive != null) Green else MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                TextButton(onClick = { picker.launch(null) }, enabled = !busy) { Text(if (drive != null) "Change" else "Connect") }
                            }
                            if (drive != null) {
                                val d = drive!!
                                if (!d.writable) Text("Read-only drive", color = MaterialTheme.colorScheme.error)
                                Spacer(Modifier.height(12.dp))
                                if (d.total != null && d.free != null) {
                                    LinearProgressIndicator(progress = { ((d.total - d.free).toFloat() / d.total).coerceIn(0f,1f) }, modifier = Modifier.fillMaxWidth(), color = Green)
                                    Spacer(Modifier.height(8.dp))
                                    Text("${sizeStr(d.total - d.free)} used · ${sizeStr(d.free)} available")
                                    Text("Total: ${sizeStr(d.total)}", style = MaterialTheme.typography.bodySmall)
                                } else Text("Storage capacity unavailable")
                            } else Text("Connect a USB-C flash drive and select its backup folder.")
                        }
                    }
                    item { Text("Camera photos", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Box(Modifier.weight(1f)) { Stat("Backed up", stats?.backedPhotos, Green) }
                            Box(Modifier.weight(1f)) { Stat("New photos", stats?.newPhotos, MaterialTheme.colorScheme.onSurface) }
                        }
                    }
                    if (videos) item { Panel { Text("Videos", fontWeight = FontWeight.SemiBold); Text("${stats?.backedVideos ?: "—"} backed up · ${stats?.newVideos ?: "—"} new") } }
                    item {
                        Button(onClick = { if (busy) screen = "progress" else start("sync") }, enabled = drive?.writable == true || busy, modifier = Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(16.dp)) { Text(if (busy) "View transfer" else "Sync Now", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
                        Text("Last backup: " + dateStr(prefs.getLong("last", 0)), modifier = Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                    }
                    item {
                        Panel {
                            Action("✓", "Verify Backup", "Check actual USB file contents", drive != null && !busy && !loading) { start("verify") }
                            HorizontalDivider()
                            Action("↙", "Restore", "Copy selected files to your phone", drive != null && !busy && !loading) { browse(false) }
                            HorizontalDivider()
                            Action("▤", "Free up phone storage", "Remove only verified originals", drive != null && !busy && !loading, Color(0xFFC94646)) { browse(true) }
                        }
                    }
                    if (drive != null && stats == null && !busy) item { Text("Checking camera media and verified USB contents…", style = MaterialTheme.typography.bodySmall) }
                }
                "settings" -> LazyColumn(mod, verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 20.dp)) {
                    item { Text("Appearance", fontWeight = FontWeight.SemiBold); Panel { Choice("Theme", theme, listOf("Follow system", "Light", "Dark")) { theme = it; prefs.edit().putString("theme", it).apply() } } }
                    item { Text("Backup", fontWeight = FontWeight.SemiBold); Panel {
                        Toggle("Include videos", videos, !busy) { videos = it; prefs.edit().putBoolean("videos", it).apply(); if (it && !mediaGranted(ctx,true)) permission.launch(permissions(true)); refresh++ }
                        HorizontalDivider()
                        Toggle("Include screenshots", screenshots, !busy) {
                            screenshots = it
                            prefs.edit().putBoolean("screenshots", it).apply()
                        }
                        HorizontalDivider()
                        Action("+", "Select files manually", "Choose files to back up to USB", drive?.writable == true && !busy && !loading) {
                            filePicker.launch(arrayOf("*/*"))
                        }
                        HorizontalDivider()
                        Toggle("Organize automatically", organize, !busy) { organize = it; prefs.edit().putBoolean("organize", it).apply() }
                        HorizontalDivider()
                        Toggle("Automatic sync", auto, !busy) { auto = it; prefs.edit().putBoolean("auto", it).apply() }
                    } }
                    item { Text("Notifications", fontWeight = FontWeight.SemiBold); Panel {
                        val options = linkedMapOf("Off" to 0, "Weekly" to 7, "Every 2 weeks" to 14, "Monthly" to 30)
                        Choice("Backup reminder", options.entries.firstOrNull { it.value == reminder }?.key ?: "Off", options.keys.toList()) { reminder = options.getValue(it); prefs.edit().putInt("reminder", reminder).apply(); scheduleReminder(ctx); if (reminder > 0 && Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) permission.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
                    } }
                    item { Text("Camera Backup · 1.1.2", style = MaterialTheme.typography.bodySmall) }
                }
                "history" -> {
                    val history by produceState<JSONArray?>(null, busy) {
                        value = withContext(Dispatchers.IO) {
                            runCatching { JSONArray(prefs.getString("history", "[]")) }.getOrElse { JSONArray() }
                        }
                    }
                    val a = history
                    LazyColumn(mod, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (a?.length() == 0) item { Text("No backup sessions yet.") }
                        if (a != null) items(a.length()) { i ->
                            val r = a.getJSONObject(a.length() - i - 1)
                            Panel {
                                Text(r.optString("status"), fontWeight = FontWeight.SemiBold, color = if (r.optString("status") == "Completed") Green else MaterialTheme.colorScheme.error)
                                Text(dateStr(r.optLong("start")) + " · " + r.optString("drive"))
                                Text("${r.optInt("photos")} photos · ${r.optInt("videos")} videos · ${sizeStr(r.optLong("bytes"))}")
                                if (r.optInt("otherFiles") > 0) Text("${r.optInt("otherFiles")} other files")
                                Text("${r.optInt("success")} verified · ${r.optInt("failed")} failed · ${r.optLong("duration") / 1000}s")
                                val errors = r.optJSONArray("errors")
                                if (errors != null && errors.length() > 0) { var expanded by remember { mutableStateOf(false) }; TextButton(onClick = { expanded = !expanded }) { Text("Failed file details") }; if (expanded) for (j in 0 until errors.length()) Text(errors.getString(j), style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
                "progress" -> {
                    val progress by Transfer.progress.collectAsState()
                    val paused by Transfer.paused.collectAsState()
                    LazyColumn(mod, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        val p = progress ?: if (busy) Progress("Preparing") else Progress("Transfer", status = "Interrupted")
                        val fraction = if (p.total > 0) p.done.toFloat()/p.total else 0f
                        val seconds = ((System.currentTimeMillis() - p.started) / 1000.0).coerceAtLeast(1.0)
                        val speed = p.bytes / seconds
                        item { Panel {
                            Text(p.title, style = MaterialTheme.typography.titleLarge)
                            Text(if (busy && paused) "Paused" else p.status)
                            Text("${(fraction * 100).toInt()}%", style = MaterialTheme.typography.displaySmall)
                            LinearProgressIndicator(progress = { fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(), color = Green)
                            Text("${p.done} / ${p.total} files · ${p.verified} verified · ${p.failed} failed")
                            if (p.title != "Verifying backup") Text("${p.copied} files copied")
                            Text(p.current, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text("${sizeStr(p.bytes)} / ${sizeStr(p.totalBytes)}")
                            Text(String.format(Locale.US, "%.2f MB/s", speed / 1e6))
                            if (speed > 0 && busy) Text("Estimated time: ${((p.totalBytes - p.bytes).coerceAtLeast(0) / speed).toLong()} s")
                        } }
                        item { if (busy) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { OutlinedButton(onClick = { Transfer.paused.value = !paused }, modifier = Modifier.weight(1f)) { Text(if (paused) "Resume" else "Pause") }; OutlinedButton(onClick = { Transfer.cancelled.value = true }, modifier = Modifier.weight(1f)) { Text("Cancel") } } else Button(onClick = { screen = "home"; refresh++ }, modifier = Modifier.fillMaxWidth()) { Text("Done") } }
                        items(p.errors) { Text(it, color = MaterialTheme.colorScheme.error) }
                    }
                }
                "delete", "restore" -> Column(mod) {
                    val delete = screen == "delete"
                    if (delete) Text("Deleting originals may leave the USB drive as the only remaining copy.", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(vertical = 8.dp))
                    if (loading) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Reading and checking files…") }
                    else {
                        Row { TextButton(onClick = { selected = files.map { it.uri }.toSet() }) { Text("Select all") }; TextButton(onClick = { selected = emptySet() }) { Text("Deselect all") } }
                        Text("${selected.size} selected · ${sizeStr(files.filter { it.uri in selected }.sumOf { it.size })}")
                        if (files.isEmpty()) Text("No eligible files found.")
                        LazyVerticalGrid(columns = GridCells.Adaptive(112.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(files, key = { it.uri.toString() }) { m ->
                                val checked = m.uri in selected
                                Column(Modifier.clickable { selected = if (checked) selected - m.uri else selected + m.uri }) {
                                    Box { Thumb(m, thumbnails); Checkbox(checked, onCheckedChange = { selected = if (it) selected + m.uri else selected - m.uri }, modifier = Modifier.align(Alignment.TopEnd)) }
                                    Text(m.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        Button(onClick = {
                            if (delete) {
                                loading = true
                                scope.launch {
                                    try {
                                        val requested = verified.filter { it.phone.uri in selected }
                                        val (safe, request) = withContext(Dispatchers.IO) {
                                            val safe = e.recheck(requested) { ensureActive() }
                                            check(safe.isNotEmpty() && e.connected()) { "No selected files remain safely verified." }
                                            check(safe.size <= 2000) { "Select at most 2,000 files per deletion request." }
                                            val request = MediaStore.createDeleteRequest(ctx.contentResolver, safe)
                                            check(e.connected()) { "USB disconnected" }
                                            safe to request
                                        }
                                        deletionRequested = ArrayList(safe)
                                        deleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                                    } catch (ex: CancellationException) {
                                        throw ex
                                    } catch (ex: Exception) { error = ex.message }
                                    finally { loading = false }
                                }
                            } else { Transfer.restoreSelection = files.filter { it.uri in selected }; start("restore") }
                        }, enabled = selected.isNotEmpty() && drive != null && !busy, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp), colors = if (delete) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors()) { Text(if (delete) "Delete selected originals" else "Restore selected") }
                    }
                }
            }
        }
        pendingBackup?.let { documents ->
            AlertDialog(
                onDismissRequest = { pendingBackup = null },
                title = { Text("Low battery") },
                text = { Text("Your battery is below 30%. We recommend charging your phone before starting the backup.") },
                confirmButton = { TextButton(onClick = {
                    pendingBackup = null
                    start(if (documents.isEmpty()) "sync" else "manual", approved = true, documents = documents)
                }) { Text("Continue anyway") } },
                dismissButton = { TextButton(onClick = { pendingBackup = null }) { Text("Cancel") } },
            )
        }
        error?.let { msg -> AlertDialog(onDismissRequest = { error = null }, title = { Text("Camera Backup") }, text = { Text(msg) }, confirmButton = { TextButton(onClick = { error = null }) { Text("OK") } }) }
    }
}
@Composable private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}
@Composable private fun Stat(label: String, value: Int?, color: Color) {
    Panel { Text(label, style = MaterialTheme.typography.bodyMedium); Text(value?.toString() ?: "—", style = MaterialTheme.typography.displaySmall, color = color, fontWeight = FontWeight.SemiBold) }
}
@Composable private fun Action(icon: String, title: String, subtitle: String, enabled: Boolean, color: Color = MaterialTheme.colorScheme.onSurface, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = click).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon == "▤") Icon(Icons.Default.Delete, contentDescription = null, tint = if (enabled) color else MaterialTheme.colorScheme.outline, modifier = Modifier.width(42.dp))
        else Text(icon, color = if (enabled) color else MaterialTheme.colorScheme.outline, fontSize = 26.sp, modifier = Modifier.width(42.dp))
        Column(Modifier.weight(1f)) { Text(title, fontWeight = FontWeight.Medium, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline); Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Text("›", fontSize = 22.sp)
    }
}
@Composable private fun Toggle(label: String, value: Boolean, enabled: Boolean, change: (Boolean)->Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(label, modifier = Modifier.weight(1f)); Switch(value, change, enabled = enabled) }
}
@Composable private fun Choice(label: String, current: String, options: List<String>, change: (String)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box { Row(Modifier.fillMaxWidth().clickable { expanded = true }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); Text(current + " ▾") }; DropdownMenu(expanded, { expanded = false }) { options.forEach { value -> DropdownMenuItem(text = { Text(value) }, onClick = { change(value); expanded = false }) } } }
}
private data class ThumbnailKey(val uri: Uri, val modified: Long, val bytes: Long, val pixels: Int)

private class ThumbnailCache : LruCache<ThumbnailKey, Bitmap>(
    (Runtime.getRuntime().maxMemory() / 64).coerceIn(512 * 1024, 4 * 1024 * 1024).toInt()
) {
    override fun sizeOf(key: ThumbnailKey, value: Bitmap): Int = value.allocationByteCount
}

@OptIn(ExperimentalCoroutinesApi::class)
private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(2)

@Composable private fun Thumb(media: Media, cache: ThumbnailCache) {
    val resolver = LocalContext.current.contentResolver
    BoxWithConstraints(
        Modifier.fillMaxWidth().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        val pixels = with(LocalDensity.current) { maxWidth.roundToPx() }.coerceIn(64, 384)
        val key = ThumbnailKey(media.uri, media.date, media.size, pixels)
        val bitmap by produceState<Bitmap?>(cache.get(key), key) {
            value = cache.get(key) ?: withContext(thumbnailDispatcher) {
                suspendCancellableCoroutine { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    val result = runCatching { resolver.loadThumbnail(media.uri, Size(pixels, pixels), signal) }.getOrNull()
                    if (continuation.isActive) {
                        if (result != null) cache.put(key, result)
                        continuation.resume(result)
                    }
                }
            }
        }
        bitmap?.let { Image(it.asImageBitmap(), media.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: Text(if (media.video) "▶" else "Photo")
    }
}
