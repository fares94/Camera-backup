package com.bohamed.camerabackup

import android.content.*
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract as Docs
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*

data class Media(val uri: Uri, val name: String, val mime: String, val size: Long, val date: Long, val path: String = name, val manual: Boolean = false) {
    val video get() = mime.startsWith("video/")
}
data class Verified(val phone: Media, val usb: Media, val hash: String)
data class Drive(val name: String, val total: Long?, val free: Long?, val writable: Boolean, val fat32: Boolean)
data class Stats(val backedPhotos: Int, val newPhotos: Int, val backedVideos: Int, val newVideos: Int)
data class Progress(val title: String = "", val current: String = "", val done: Int = 0, val total: Int = 0, val bytes: Long = 0, val totalBytes: Long = 0, val verified: Int = 0, val failed: Int = 0, val started: Long = System.currentTimeMillis(), val status: String = "Running", val errors: List<String> = emptyList(), val copied: Int = 0)
class Cancelled : Exception("Cancelled")
class BackupEngine(val context: Context) {
    private val cr = context.contentResolver
    val prefs = context.getSharedPreferences("backup", Context.MODE_PRIVATE)
    var tree: Uri?
        get() = prefs.getString("tree", null)?.let(Uri::parse)
        set(value) { prefs.edit().putString("tree", value?.toString()).apply() }
    fun drive(): Drive? {
        val t = tree ?: return null
        val volumeId = runCatching { Docs.getTreeDocumentId(t).substringBefore(':') }.getOrNull() ?: return null
        val volume = context.getSystemService(StorageManager::class.java).storageVolumes.firstOrNull {
            it.uuid.equals(volumeId, true) && it.isRemovable && (it.state == Environment.MEDIA_MOUNTED || it.state == Environment.MEDIA_MOUNTED_READ_ONLY)
        } ?: return null
        if (cr.persistedUriPermissions.none { it.uri == t && it.isReadPermission }) return null
        val directory = volume.directory
        val fat32 = runCatching { java.io.File("/proc/mounts").useLines { lines -> lines.any { line ->
            val parts = line.split(' ')
            parts.size > 2 && parts[2] == "vfat" && parts[1].substringAfterLast('/') == volumeId
        } } }.getOrDefault(false)
        return Drive(volume.getDescription(context), directory?.totalSpace?.takeIf { it > 0 }, directory?.usableSpace?.takeIf { directory.totalSpace > 0 }, volume.state == Environment.MEDIA_MOUNTED && cr.persistedUriPermissions.any { it.uri == t && it.isWritePermission }, fat32)
    }
    fun root(): Uri {
        val t = tree ?: error("Select a USB destination")
        check(drive() != null) { "USB unavailable or permission revoked" }
        return Docs.buildDocumentUriUsingTree(t, Docs.getTreeDocumentId(t))
    }
    fun authorize(t: Uri) {
        require(t.authority == "com.android.externalstorage.documents") { "Select a removable USB storage folder" }
        val id = Docs.getTreeDocumentId(t).substringBefore(':')
        require(context.getSystemService(StorageManager::class.java).storageVolumes.any { it.isRemovable && it.uuid.equals(id, true) }) { "Select a removable USB drive" }
        cr.takePersistableUriPermission(t, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        tree = t
        prefs.edit().putStringSet("drives", (prefs.getStringSet("drives", emptySet()) ?: emptySet()) + t.toString()).apply()
    }
    fun selectConnected(): Boolean {
        if (drive() != null) return true
        val previous = tree
        for (s in prefs.getStringSet("drives", emptySet()).orEmpty()) {
            tree = Uri.parse(s)
            if (drive() != null) return true
        }
        tree = previous
        return false
    }
    fun phone(
        includeVideos: Boolean = prefs.getBoolean("videos", false),
        includeScreenshots: Boolean = prefs.getBoolean("screenshots", false),
    ): List<Media> {
        val output = mutableListOf<Media>()
        fun query(collection: Uri, paths: List<String>) {
            val cols = arrayOf("_id", "_display_name", "mime_type", "_size", "datetaken", "date_modified")
            cr.query(collection, cols, "relative_path COLLATE NOCASE IN (${paths.joinToString { "?" }}) AND is_pending = 0 AND is_trashed = 0", paths.toTypedArray(), "_id DESC")?.use { c ->
                while (c.moveToNext()) {
                    val u = ContentUris.withAppendedId(collection, c.getLong(0))
                    output += Media(u, c.getString(1), c.getString(2) ?: "application/octet-stream", c.getLong(3), c.getLong(4).takeIf { it > 0 } ?: c.getLong(5) * 1000)
                }
            }
        }
        val camera = listOf("DCIM/Camera/")
        val screenshots = if (includeScreenshots) listOf("DCIM/Screenshots/", "Pictures/Screenshots/") else emptyList()
        query(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), camera + screenshots)
        if (includeVideos) query(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), camera)
        return output
    }
    private fun pickedMedia(uri: Uri): Media {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return cr.query(uri, columns, null, null, null)?.use { cursor ->
            check(cursor.moveToFirst()) { "Selected file is unavailable" }
            val name = cursor.getString(0)
            check(!name.isNullOrBlank() && name != "." && name != ".." && '/' !in name) { "Invalid filename" }
            val size = if (cursor.isNull(1)) -1L else cursor.getLong(1)
            Media(uri, name, cr.getType(uri) ?: "application/octet-stream", size, System.currentTimeMillis(), manual = true)
        } ?: error("Unable to read selected file")
    }
    private data class Doc(val uri: Uri, val name: String, val mime: String, val size: Long, val date: Long)
    private fun children(dir: Uri): List<Doc> {
        val t = tree ?: error("USB unavailable")
        val u = Docs.buildChildDocumentsUriUsingTree(t, Docs.getDocumentId(dir))
        val cols = arrayOf("document_id", "_display_name", "mime_type", "_size", "last_modified")
        val result = mutableListOf<Doc>()
        val cursor = cr.query(u, cols, null, null, null) ?: error("Unable to read USB")
        cursor.use { while (it.moveToNext()) result += Doc(Docs.buildDocumentUriUsingTree(t, it.getString(0)), it.getString(1), it.getString(2), it.getLong(3), it.getLong(4)) }
        return result
    }
    private fun folder(parent: Uri, name: String): Uri {
        val existing = children(parent).firstOrNull { it.name == name && it.mime == Docs.Document.MIME_TYPE_DIR }
        return existing?.uri ?: Docs.createDocument(cr, parent, Docs.Document.MIME_TYPE_DIR, name) ?: error("Unable to create folder")
    }
    private fun backupRoot(create: Boolean): Uri {
        val r = root()
        if (Docs.getDocumentId(r).substringAfterLast(':').substringAfterLast('/') == "Camera Backup") return r
        return children(r).firstOrNull { it.name == "Camera Backup" && it.mime == Docs.Document.MIME_TYPE_DIR }?.uri
            ?: if (create) folder(r, "Camera Backup") else error("No Camera Backup folder")
    }
    fun usb(includeManual: Boolean = false): List<Media> {
        val r = try { backupRoot(false) } catch (e: IllegalStateException) { if (e.message == "No Camera Backup folder") return emptyList() else throw e }
        val out = mutableListOf<Media>()
        fun scan(dir: Uri, path: String, manual: Boolean = false) {
            for (d in children(dir)) {
                if (d.name.startsWith(".cb-") && d.name.endsWith(".cbpartial")) continue
                if (!manual && (d.name.startsWith(".cb-") || d.name == "CameraBackupIndex" || d.name.endsWith(".cbpartial"))) continue
                if (d.mime == Docs.Document.MIME_TYPE_DIR) scan(d.uri, path + d.name + "/", manual || (path.isEmpty() && d.name == "Manually selected files"))
                else {
                    val mime = if (d.mime.startsWith("image/") || d.mime.startsWith("video/")) d.mime else MimeTypeMap.getSingleton().getMimeTypeFromExtension(d.name.substringAfterLast('.').lowercase()) ?: d.mime
                    if ((manual && includeManual) || mime.startsWith("image/") || mime.startsWith("video/") || d.name.endsWith(".dng", true)) out += Media(d.uri, d.name, mime, d.size, d.date, path + d.name)
                }
            }
        }
        scan(r, "")
        return out
    }
    fun sourceUri(m: Media): Uri = if (!m.manual && m.uri.authority == "media") MediaStore.setRequireOriginal(m.uri) else m.uri
    private fun input(m: Media): InputStream = cr.openInputStream(sourceUri(m)) ?: error("Unable to read ${m.name}")
    fun hash(m: Media, checkpoint: () -> Unit = {}): String = input(m).use { sha256(it, checkpoint) }
    fun index(checkpoint: () -> Unit = {}): Map<String, List<Media>> {
        val map = mutableMapOf<String, MutableList<Media>>()
        for (m in usb(includeManual = true)) { checkpoint(); val h = hash(m, checkpoint); map.getOrPut(h) { mutableListOf() }.add(m) }
        return map
    }
    fun eligible(includeVideos: Boolean = true, checkpoint: () -> Unit = {}): List<Verified> {
        val index = index(checkpoint)
        return phone(includeVideos).mapNotNull { p ->
            checkpoint()
            val h = hash(p, checkpoint)
            index[h]?.firstOrNull { it.size == p.size }?.let { Verified(p, it, h) }
        }
    }
    fun recheck(selected: List<Verified>): List<Uri> {
        check(drive() != null) { "USB disconnected" }
        val current = phone(true).associateBy { it.uri }
        return selected.mapNotNull { v ->
            val p = current[v.phone.uri] ?: return@mapNotNull null
            if (hash(p) == v.hash && hash(v.usb) == v.hash && drive() != null) p.uri else null
        }.also { check(drive() != null) { "USB disconnected" } }
    }
    fun stats(): Stats {
        val all = phone()
        val matches = if (drive() != null) eligible(prefs.getBoolean("videos", false)).map { it.phone.uri }.toSet() else emptySet()
        return Stats(all.count { !it.video && it.uri in matches }, all.count { !it.video && it.uri !in matches }, all.count { it.video && it.uri in matches }, all.count { it.video && it.uri !in matches })
    }
    private fun journal(m: Media, h: String, path: String, capture: Long, verified: Boolean = true) {
        val dir = folder(backupRoot(true), "CameraBackupIndex")
        val json = JSONObject().put("schemaVersion", 1).put("name", m.name).put("relativePath", path).put("size", m.size).put("sha256", h).put("captureDate", capture).put("backupTimestamp", System.currentTimeMillis()).put("verified", verified)
        val tmp = Docs.createDocument(cr, dir, "application/octet-stream", ".cb-${UUID.randomUUID()}.cbpartial") ?: error("Cannot create manifest record")
        cr.openOutputStream(tmp, "w")!!.use { it.write(json.toString().toByteArray()) }
        check(Docs.renameDocument(cr, tmp, "${UUID.randomUUID()}.json") != null) { "Manifest update failed" }
    }
    fun manifest(): List<JSONObject> {
        val r = try { backupRoot(false) } catch (_: Exception) { return emptyList() }
        val dir = children(r).firstOrNull { it.name == "CameraBackupIndex" } ?: return emptyList()
        return children(dir.uri).filter { it.name.endsWith(".json") }.mapNotNull { d ->
            runCatching { cr.openInputStream(d.uri)!!.bufferedReader().use { JSONObject(it.readText()) }.also { check(it.getInt("schemaVersion") == 1) } }.getOrNull()
        }.sortedByDescending { it.optLong("backupTimestamp") }
    }
    private fun destination(m: Media): Pair<Uri, String> {
        if (m.manual) {
            val dir = folder(backupRoot(true), "Manually selected files")
            val documents = children(dir)
            if (documents.none { it.name.equals(m.name, true) }) return dir to "Manually selected files/"
            val subfolder = uniqueName("Files", documents.map { it.name }.toSet())
            return folder(dir, subfolder) to "Manually selected files/$subfolder/"
        }
        val r = backupRoot(true)
        if (!prefs.getBoolean("organize", true)) return r to ""
        val device = (android.provider.Settings.Global.getString(context.contentResolver, "device_name") ?: Build.MODEL).replace(Regex("[/\\\\:]"), "_").take(80).ifBlank { "Android" }
        val date = Date(m.date.takeIf { it > 0 } ?: System.currentTimeMillis())
        val year = SimpleDateFormat("yyyy", Locale.US).format(date)
        val month = SimpleDateFormat("MMMM", Locale.US).format(date)
        return folder(folder(folder(r, device), year), month) to "$device/$year/$month/"
    }
    private fun copy(m: Media, target: Uri, checkpoint: () -> Unit, bytes: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        input(m).use { src ->
            cr.openOutputStream(target, "w")!!.use { dst ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    checkpoint()
                    val n = src.read(buffer)
                    if (n < 0) break
                    dst.write(buffer, 0, n); digest.update(buffer, 0, n); bytes(n.toLong())
                }
                dst.flush()
            }
        }
        return digest.digest().hex()
    }
    fun sync(checkpoint: () -> Unit, report: (Progress) -> Unit, selected: List<Uri>? = null): Progress {
        val start = System.currentTimeMillis()
        var p = Progress("Backing up", total = selected?.size ?: 0, started = start)
        report(p)
        var photos = 0; var videos = 0; var otherFiles = 0
        try {
            check(drive()?.writable == true) { "USB drive is read-only or unavailable" }
            val known = index(checkpoint).toMutableMap()
            val existingRecords = manifest().distinctBy { it.optString("relativePath") }.associateBy { it.optString("relativePath") }
            val all = selected?.mapNotNull { uri ->
                checkpoint()
                try {
                    pickedMedia(uri)
                } catch (e: Exception) {
                    p = p.copy(done = p.done + 1, failed = p.failed + 1, errors = p.errors + (e.message ?: "Unable to read selected file"))
                    null
                }
            } ?: phone()
            val planned = all.mapNotNull { m ->
                checkpoint()
                try {
                    m to hash(m, checkpoint)
                } catch (e: Exception) {
                    if (selected == null || e is Cancelled || drive() == null) throw e
                    p = p.copy(done = p.done + 1, failed = p.failed + 1, errors = p.errors + "${m.name}: ${e.message}")
                    null
                }
            }
            p = p.copy(total = selected?.size ?: all.size, totalBytes = planned.filter { (m, h) ->
                known[h].orEmpty().none { m.size < 0 || it.size == m.size }
            }.distinctBy { it.second }.sumOf { it.first.size.coerceAtLeast(0) })
            report(p)
            for ((m, h) in planned) {
                checkpoint()
                p = p.copy(current = m.name); report(p)
                var pending: Uri? = null
                try {
                    check(hash(m, checkpoint) == h) { "Original changed during backup" }
                    val match = known[h].orEmpty().firstOrNull { m.size < 0 || it.size == m.size }
                    if (match != null) {
                        check(hash(match, checkpoint) == h) { "USB copy changed during backup" }
                        if (existingRecords[match.path]?.optString("sha256") != h || existingRecords[match.path]?.optBoolean("verified") != true) journal(match, h, match.path, m.date)
                        p = p.copy(verified = p.verified + 1)
                    } else {
                        check(drive() != null) { "USB disconnected" }
                        val free = drive()?.free
                        check(free == null || free >= m.size) { "Insufficient USB space" }
                        check(drive()?.fat32 != true || m.size <= 4_294_967_295L) { "File exceeds FAT32 maximum size" }
                        val (dir, path) = destination(m)
                        val name = if (m.manual) m.name else uniqueName(m.name, children(dir).map { it.name }.toSet())
                        val tmp = Docs.createDocument(cr, dir, "application/octet-stream", ".cb-${UUID.randomUUID()}.cbpartial") ?: error("Cannot create temporary file")
                        pending = tmp
                        var written = 0L
                        val copied = copy(m, tmp, checkpoint) { n ->
                            written += n
                            p = p.copy(bytes = p.bytes + n, totalBytes = p.totalBytes + if (m.size < 0) n else 0L)
                            report(p)
                        }
                        check(copied == h && hash(m.copy(uri = tmp), checkpoint) == h && hash(m, checkpoint) == h) { "Verification failed or original changed" }
                        check(children(dir).none { it.name.equals(name, true) }) { "Filename conflict" }
                        val final = Docs.renameDocument(cr, tmp, name) ?: error("Unable to finalize file")
                        pending = final
                        val actual = children(dir).firstOrNull { Docs.getDocumentId(it.uri) == Docs.getDocumentId(final) } ?: error("Final file not found")
                        val dest = m.copy(uri = final, name = actual.name, path = path + actual.name, size = actual.size)
                        check(dest.size == written && (m.size < 0 || dest.size == m.size) &&
                            (!m.manual || actual.name == m.name) && hash(dest, checkpoint) == h) { "Final verification failed" }
                        journal(dest, h, dest.path, m.date)
                        pending = null
                        known[h] = known[h].orEmpty() + dest
                        when {
                            m.video -> videos++
                            !m.manual || m.mime.startsWith("image/") -> photos++
                            else -> otherFiles++
                        }
                        p = p.copy(verified = p.verified + 1, copied = p.copied + 1)
                    }
                } catch (e: Cancelled) { throw e } catch (e: Exception) {
                    p = p.copy(failed = p.failed + 1, errors = p.errors + "${m.name}: ${e.message}")
                    if (drive() == null) throw e
                } finally {
                    pending?.let { runCatching { Docs.deleteDocument(cr, it) } }
                }
                p = p.copy(done = p.done + 1); report(p)
            }
            p = p.copy(status = if (p.failed == 0) "Completed" else "Failed")
        } catch (_: Cancelled) { p = p.copy(status = "Cancelled") }
        catch (e: Exception) { p = p.copy(status = "Interrupted", errors = p.errors + (e.message ?: "USB unavailable")) }
        if (p.status == "Completed") prefs.edit().putLong("last", System.currentTimeMillis()).apply()
        saveHistory(p, photos, videos, otherFiles)
        report(p)
        return p
    }
    fun verify(checkpoint: () -> Unit, report: (Progress) -> Unit): Progress {
        val files = usb(includeManual = true); val records = manifest().distinctBy { it.optString("relativePath") }
        val map = files.associateBy { it.path }
        var p = Progress("Verifying backup", total = records.size + files.count { f -> records.none { it.optString("relativePath") == f.path } })
        for (r in records) {
            checkpoint()
            val path = r.optString("relativePath"); val m = map[path]
            val ok = m != null && r.optBoolean("verified") && runCatching { hash(m, checkpoint) == r.getString("sha256") && m.size == r.getLong("size") }.getOrDefault(false)
            p = p.copy(current = path, done = p.done + 1, verified = p.verified + if (ok) 1 else 0, failed = p.failed + if (ok) 0 else 1, errors = if (ok) p.errors else p.errors + "$path: missing or changed"); report(p)
        }
        for (m in files.filter { f -> records.none { it.optString("relativePath") == f.path } }) {
            checkpoint()
            val h = hash(m, checkpoint)
            val matching = phone(true).filter { it.size == m.size }.any { hash(it, checkpoint) == h }
            if (drive()?.writable == true) journal(m, h, m.path, m.date, matching)
            p = p.copy(current = m.path, done = p.done + 1, verified = p.verified + if (matching) 1 else 0, failed = p.failed + if (matching) 0 else 1, errors = if (matching) p.errors else p.errors + "${m.path}: no trusted reference"); report(p)
        }
        return p.copy(status = if (p.failed == 0) "Completed" else "Failed").also(report)
    }
    fun restore(files: List<Media>, checkpoint: () -> Unit, report: (Progress) -> Unit): Progress {
        val originals = phone(true).map { hash(it, checkpoint) }.toMutableSet()
        val records = manifest().sortedBy { it.optLong("backupTimestamp") }.associateBy { it.optString("relativePath") }
        var p = Progress("Restoring", total = files.size, totalBytes = files.sumOf { it.size })
        for (m in files) {
            checkpoint(); p = p.copy(current = m.name); report(p)
            var pending: Uri? = null
            try {
                val h = hash(m, checkpoint)
                check(records[m.path]?.optString("sha256") == h) { "USB file has no valid verification record" }
                if (h !in originals) {
                    val name = uniqueName(m.name, phone(true).map { it.name }.toSet())
                    val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, m.mime); put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/"); put(MediaStore.MediaColumns.IS_PENDING, 1); put("datetaken", records[m.path]?.optLong("captureDate") ?: m.date) }
                    val collection = if (m.video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    val target = cr.insert(collection, values) ?: error("Cannot create phone file"); pending = target
                    check(copy(m, target, checkpoint) { n -> p = p.copy(bytes = p.bytes + n); report(p) } == h && hash(m.copy(uri = target), checkpoint) == h) { "Restore validation failed" }
                    cr.update(target, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    pending = null; originals.add(h); p = p.copy(copied = p.copied + 1)
                }
                p = p.copy(verified = p.verified + 1)
            } catch (e: Exception) {
                pending?.let { runCatching { cr.delete(it, null, null) } }
                if (e is Cancelled) throw e
                p = p.copy(failed = p.failed + 1, errors = p.errors + "${m.name}: ${e.message}")
            }
            p = p.copy(done = p.done + 1); report(p)
        }
        return p.copy(status = if (p.failed == 0) "Completed" else "Failed").also(report)
    }
    private fun saveHistory(p: Progress, photos: Int, videos: Int, otherFiles: Int) {
        val a = org.json.JSONArray(prefs.getString("history", "[]"))
        a.put(JSONObject().put("start", p.started).put("drive", drive()?.name ?: "USB").put("photos", photos).put("videos", videos).put("otherFiles", otherFiles).put("bytes", p.bytes).put("duration", System.currentTimeMillis() - p.started).put("success", p.verified).put("failed", p.failed).put("status", p.status).put("errors", org.json.JSONArray(p.errors)))
        prefs.edit().putString("history", a.toString()).apply()
    }
}
fun uniqueName(name: String, existing: Set<String>): String {
    var n = name; var i = 1
    val base = name.substringBeforeLast('.', name); val ext = if ('.' in name) "." + name.substringAfterLast('.') else ""
    val names = existing.map { it.lowercase(Locale.ROOT) }.toHashSet()
    while (n.lowercase(Locale.ROOT) in names) n = "$base (${i++})$ext"
    return n
}
fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
fun sha256(input: InputStream, checkpoint: () -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256"); val b = ByteArray(256 * 1024)
    while (true) { checkpoint(); val n = input.read(b); if (n < 0) break; digest.update(b, 0, n) }
    return digest.digest().hex()
}
