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
class BackupEngine(val context: Context, private val pinnedTree: Uri? = null) {
    private val cr = context.contentResolver
    val prefs = context.getSharedPreferences("backup", Context.MODE_PRIVATE)
    var tree: Uri?
        get() = pinnedTree ?: prefs.getString("tree", null)?.let(Uri::parse)
        set(value) { prefs.edit().putString("tree", value?.toString()).apply() }
    private fun mountedVolume(t: Uri) = context.getSystemService(StorageManager::class.java).storageVolumes.firstOrNull {
        it.uuid.equals(Docs.getTreeDocumentId(t).substringBefore(':'), true) && it.isRemovable &&
            (it.state == Environment.MEDIA_MOUNTED || it.state == Environment.MEDIA_MOUNTED_READ_ONLY)
    }
    fun connected(): Boolean = tree?.let { runCatching { mountedVolume(it) != null }.getOrDefault(false) } == true

    private fun freeSpace(): Long? = tree?.let(::mountedVolume)?.directory?.let {
        it.usableSpace.takeIf { _ -> it.totalSpace > 0 }
    }

    fun drive(): Drive? = tree?.let(::drive)

    private fun drive(t: Uri): Drive? {
        val volumeId = runCatching { Docs.getTreeDocumentId(t).substringBefore(':') }.getOrNull() ?: return null
        val volume = mountedVolume(t) ?: return null
        val permissions = cr.persistedUriPermissions.firstOrNull { it.uri == t && it.isReadPermission } ?: return null
        val directory = volume.directory
        val fat32 = runCatching { java.io.File("/proc/mounts").useLines { lines -> lines.any { line ->
            val parts = line.split(' ')
            parts.size > 2 && parts[2] == "vfat" && parts[1].substringAfterLast('/').equals(volumeId, true)
        } } }.getOrDefault(false)
        return Drive(volume.getDescription(context), directory?.totalSpace?.takeIf { it > 0 }, directory?.usableSpace?.takeIf { directory.totalSpace > 0 }, volume.state == Environment.MEDIA_MOUNTED && permissions.isWritePermission, fat32)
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
    fun selectConnected(): Drive? {
        drive()?.let { return it }
        for (saved in prefs.getStringSet("drives", emptySet()).orEmpty()) {
            val candidate = Uri.parse(saved)
            val drive = drive(candidate) ?: continue
            tree = candidate
            return drive
        }
        return null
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
    fun usb(includeManual: Boolean = false, checkpoint: () -> Unit = {}): List<Media> {
        val r = try { backupRoot(false) } catch (e: IllegalStateException) { if (e.message == "No Camera Backup folder") return emptyList() else throw e }
        val out = mutableListOf<Media>()
        fun scan(dir: Uri, path: String, manual: Boolean = false) {
            checkpoint()
            for (d in children(dir)) {
                checkpoint()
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
    private fun hash(m: Media, checkpoint: () -> Unit, buffer: ByteArray): String =
        input(m).use { stream -> streamDigest(stream, buffer, checkpoint) }

    fun eligible(includeVideos: Boolean = true, checkpoint: () -> Unit = {}): List<Verified> =
        eligible(phone(includeVideos), checkpoint)

    private fun eligible(files: List<Media>, checkpoint: () -> Unit): List<Verified> {
        val index = BackupCandidates(usb(includeManual = true, checkpoint = checkpoint), Media::size)
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        return files.mapNotNull { file ->
            checkpoint()
            if (!index.hasCandidates(file.size)) return@mapNotNull null
            val digest = hash(file, checkpoint, buffer)
            index.find(file.size, digest) { hash(it, checkpoint, buffer) }?.let { Verified(file, it, digest) }
        }
    }
    fun recheck(selected: List<Verified>, checkpoint: () -> Unit = {}): List<Uri> {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        check(drive() != null) { "USB disconnected" }
        val current = phone(true).associateBy { it.uri }
        return selected.mapNotNull { v ->
            val p = current[v.phone.uri] ?: return@mapNotNull null
            if (tree?.let(Docs::getTreeDocumentId) != Docs.getTreeDocumentId(v.usb.uri)) return@mapNotNull null
            if (hash(p, checkpoint, buffer) == v.hash && hash(v.usb, checkpoint, buffer) == v.hash && connected()) p.uri else null
        }.also { check(drive() != null) { "USB disconnected" } }
    }
    fun stats(checkpoint: () -> Unit = {}): Stats {
        val all = phone()
        val matches = if (drive() != null) eligible(all, checkpoint).map { it.phone.uri }.toSet() else emptySet()
        return Stats(all.count { !it.video && it.uri in matches }, all.count { !it.video && it.uri !in matches }, all.count { it.video && it.uri in matches }, all.count { it.video && it.uri !in matches })
    }
    private fun journal(dir: Uri, m: Media, h: String, path: String, capture: Long, verified: Boolean = true) {
        val json = JSONObject().put("schemaVersion", 1).put("name", m.name).put("relativePath", path).put("size", m.size).put("sha256", h).put("captureDate", capture).put("backupTimestamp", System.currentTimeMillis()).put("verified", verified)
        val tmp = Docs.createDocument(cr, dir, "application/octet-stream", ".cb-${UUID.randomUUID()}.cbpartial") ?: error("Cannot create manifest record")
        try {
            cr.openOutputStream(tmp, "w")!!.use { it.write(json.toString().toByteArray()) }
            check(Docs.renameDocument(cr, tmp, "${UUID.randomUUID()}.json") != null) { "Manifest update failed" }
        } catch (e: Exception) {
            runCatching { Docs.deleteDocument(cr, tmp) }
            throw e
        }
    }
    private fun manifest(checkpoint: () -> Unit = {}): List<JSONObject> {
        val r = try { backupRoot(false) } catch (_: Exception) { return emptyList() }
        val dir = children(r).firstOrNull { it.name == "CameraBackupIndex" } ?: return emptyList()
        val buffer = CharArray(8192)
        return children(dir.uri).filter { it.name.endsWith(".json") }.mapNotNull { d ->
            checkpoint()
            runCatching {
                cr.openInputStream(d.uri)!!.bufferedReader().use { reader ->
                    var count = 0
                    while (count < buffer.size) {
                        val read = reader.read(buffer, count, buffer.size - count)
                        if (read < 0) break
                        count += read
                    }
                    check(count < buffer.size) { "Oversized index record" }
                    JSONObject(String(buffer, 0, count)).also { check(it.getInt("schemaVersion") == 1) }
                }
            }.getOrNull()
        }.sortedByDescending { it.optLong("backupTimestamp") }
    }
    private inner class Destination {
        val folders = mutableMapOf<String, Uri>()
        val names = mutableMapOf<Uri, MutableSet<String>>()
        val root by lazy { backupRoot(true) }
        val journal by lazy { folder(root, "CameraBackupIndex") }
        private val device by lazy {
            (android.provider.Settings.Global.getString(cr, "device_name") ?: Build.MODEL)
                .replace(Regex("[/\\\\:]"), "_").take(80).ifBlank { "Android" }
        }
        private val organized = prefs.getBoolean("organize", true)
        private val yearFormat = SimpleDateFormat("yyyy", Locale.US)
        private val monthFormat = SimpleDateFormat("MMMM", Locale.US)

        private fun directory(path: String): Uri {
            if (path.isEmpty()) return root
            return folders.getOrPut(path) {
                val relative = path.dropLast(1)
                val parent = directory(relative.substringBeforeLast('/', "").let { if (it.isEmpty()) it else "$it/" })
                folder(parent, relative.substringAfterLast('/'))
            }
        }

        private fun namesIn(dir: Uri): MutableSet<String> =
            names.getOrPut(dir) { children(dir).mapTo(mutableSetOf()) { it.name.lowercase(Locale.ROOT) } }

        fun file(m: Media): Triple<Uri, String, String> {
            var path = when {
                m.manual -> "Manually selected files/"
                !organized -> ""
                else -> {
                    val date = Date(m.date.takeIf { it > 0 } ?: System.currentTimeMillis())
                    "$device/${yearFormat.format(date)}/${monthFormat.format(date)}/"
                }
            }
            var dir = directory(path)
            if (m.manual && m.name.lowercase(Locale.ROOT) in namesIn(dir)) {
                val subfolder = availableName("Files", namesIn(dir))
                namesIn(dir).add(subfolder.lowercase(Locale.ROOT))
                path += "$subfolder/"
                dir = directory(path)
            }
            return Triple(dir, path, if (m.manual) m.name else availableName(m.name, namesIn(dir)))
        }
    }

    private fun finalized(uri: Uri, source: Media, path: String): Media {
        val columns = arrayOf("_display_name", "_size")
        return cr.query(uri, columns, null, null, null)?.use { cursor ->
            check(cursor.moveToFirst() && !cursor.isNull(1)) { "Final file not found" }
            val name = cursor.getString(0)
            source.copy(uri = uri, name = name, path = path + name, size = cursor.getLong(1))
        } ?: error("Final file not found")
    }

    private fun copy(m: Media, target: Uri, buffer: ByteArray, checkpoint: () -> Unit, bytes: (Long) -> Unit): String =
        input(m).use { src ->
            val output = cr.openOutputStream(target, "w") ?: error("Unable to open destination")
            output.use { dst ->
                streamDigest(src, buffer, checkpoint) { n ->
                    dst.write(buffer, 0, n)
                    bytes(n.toLong())
                }.also { dst.flush() }
            }
        }
    fun sync(checkpoint: () -> Unit, report: (Progress) -> Unit, selected: List<Uri>? = null): Progress {
        var p = Progress("Backing up", total = selected?.size ?: 0)
        report(p)
        var photos = 0
        var videos = 0
        var otherFiles = 0
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        val errors = mutableListOf<String>()
        try {
            val targetDrive = drive()
            check(targetDrive?.writable == true) { "USB drive is read-only or unavailable" }
            val destination = Destination()
            val known = BackupCandidates(usb(includeManual = true, checkpoint = checkpoint), Media::size)
            val existingRecords by lazy {
                manifest(checkpoint).distinctBy { it.optString("relativePath") }
                    .associateBy { it.optString("relativePath") }
            }
            val writtenRecords = mutableMapOf<String, String>()
            val all = selected?.mapNotNull { uri ->
                checkpoint()
                try {
                    pickedMedia(uri)
                } catch (e: Exception) {
                    errors.add(e.message ?: "Unable to read selected file")
                    p = p.copy(done = p.done + 1, failed = p.failed + 1)
                    null
                }
            } ?: phone()
            p = p.copy(total = selected?.size ?: all.size, totalBytes = all.sumOf { it.size.coerceAtLeast(0) })
            report(p)
            for (m in all) {
                checkpoint()
                p = p.copy(current = m.name)
                report(p)
                try {
                    val sourceHash = if (known.hasCandidates(m.size)) hash(m, checkpoint, buffer) else null
                    val match = sourceHash?.let { h -> known.find(m.size, h) { hash(it, checkpoint, buffer) } }
                    if (match != null) {
                        if (writtenRecords[match.path] != sourceHash) {
                            val record = existingRecords[match.path]
                            if (record?.optString("sha256") != sourceHash || record?.optBoolean("verified") != true) {
                                journal(destination.journal, match, checkNotNull(sourceHash), match.path, m.date)
                            }
                            writtenRecords[match.path] = checkNotNull(sourceHash)
                        }
                        p = p.copy(verified = p.verified + 1, totalBytes = p.totalBytes - m.size.coerceAtLeast(0))
                    } else {
                        val free = freeSpace()
                        check(free == null || free >= m.size) { "Insufficient USB space" }
                        val limit = if (targetDrive.fat32) 4_294_967_295L else Long.MAX_VALUE
                        check(m.size <= limit) { "File exceeds FAT32 maximum size" }
                        val (dir, path, name) = destination.file(m)
                        val tmp = Docs.createDocument(cr, dir, "application/octet-stream", ".cb-${UUID.randomUUID()}.cbpartial")
                            ?: error("Cannot create temporary file")
                        val (dest, digest) = backupTransaction(tmp, { Docs.deleteDocument(cr, it) }) { trackFinal ->
                            var written = 0L
                            var updateAt = 0L
                            val previousBytes = p.bytes
                            val plannedBytes = p.totalBytes
                            fun updateBytes() {
                                val copiedBytes = previousBytes + written
                                p = p.copy(bytes = copiedBytes, totalBytes = maxOf(plannedBytes + if (m.size < 0) written else 0L, copiedBytes))
                                report(p)
                            }
                            val digest = try {
                                copy(m, tmp, buffer, checkpoint) { n ->
                                    written += n
                                    check(written <= limit) { "File exceeds FAT32 maximum size" }
                                    val now = android.os.SystemClock.elapsedRealtime()
                                    if (now >= updateAt) {
                                        updateAt = now + 200
                                        updateBytes()
                                    }
                                }
                            } finally {
                                updateBytes()
                            }
                            check((m.size < 0 || written == m.size) && digest == (sourceHash ?: hash(m, checkpoint, buffer))) {
                                "Original changed during backup"
                            }
                            val final = Docs.renameDocument(cr, tmp, name) ?: error("Unable to finalize file")
                            trackFinal(final)
                            val dest = finalized(final, m, path)
                            check(dest.size == written && (!m.manual || dest.name == m.name) && hash(dest, checkpoint, buffer) == digest) {
                                "Final verification failed"
                            }
                            journal(destination.journal, dest, digest, dest.path, m.date)
                            dest to digest
                        }
                        destination.names[dir]?.add(dest.name.lowercase(Locale.ROOT))
                        known.add(dest, digest)
                        writtenRecords[dest.path] = digest
                        when {
                            m.video -> videos++
                            !m.manual || m.mime.startsWith("image/") -> photos++
                            else -> otherFiles++
                        }
                        p = p.copy(verified = p.verified + 1, copied = p.copied + 1)
                    }
                } catch (e: Cancelled) {
                    throw e
                } catch (e: Exception) {
                    errors.add("${m.name}: ${e.message}")
                    p = p.copy(failed = p.failed + 1)
                    if (!connected()) throw e
                }
                p = p.copy(done = p.done + 1)
                report(p)
            }
            p = p.copy(status = if (p.failed == 0) "Completed" else "Failed")
        } catch (_: Cancelled) {
            p = p.copy(status = "Cancelled")
        } catch (e: Exception) {
            errors.add(e.message ?: "USB unavailable")
            p = p.copy(status = "Interrupted")
        }
        p = p.copy(errors = errors.toList())
        if (p.status == "Completed") prefs.edit().putLong("last", System.currentTimeMillis()).apply()
        saveHistory(p, photos, videos, otherFiles)
        report(p)
        return p
    }
    fun verify(checkpoint: () -> Unit, report: (Progress) -> Unit): Progress {
        val files = usb(includeManual = true, checkpoint = checkpoint)
        val records = manifest(checkpoint).distinctBy { it.optString("relativePath") }
        val paths = records.mapTo(hashSetOf()) { it.optString("relativePath") }
        val map = files.associateBy { it.path }
        val unrecorded = files.filter { it.path !in paths }
        val originals by lazy { BackupCandidates(phone(true), Media::size) }
        val indexFolder by lazy { folder(backupRoot(true), "CameraBackupIndex") }
        val writable = drive()?.writable == true
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        val errors = mutableListOf<String>()
        var p = Progress("Verifying backup", total = records.size + unrecorded.size)
        for (r in records) {
            checkpoint()
            val path = r.optString("relativePath")
            val m = map[path]
            val ok = try {
                m != null && r.optBoolean("verified") && m.size == r.getLong("size") && hash(m, checkpoint, buffer) == r.getString("sha256")
            } catch (e: Cancelled) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!ok) errors.add("$path: missing or changed")
            p = p.copy(current = path, done = p.done + 1, verified = p.verified + if (ok) 1 else 0, failed = p.failed + if (ok) 0 else 1)
            report(p)
        }
        for (m in unrecorded) {
            checkpoint()
            val h = hash(m, checkpoint, buffer)
            val matching = originals.find(m.size, h) { hash(it, checkpoint, buffer) } != null
            if (writable) journal(indexFolder, m, h, m.path, m.date, matching)
            if (!matching) errors.add("${m.path}: no trusted reference")
            p = p.copy(current = m.path, done = p.done + 1, verified = p.verified + if (matching) 1 else 0, failed = p.failed + if (matching) 0 else 1)
            report(p)
        }
        p = p.copy(errors = errors.toList())
        return p.copy(status = if (p.failed == 0) "Completed" else "Failed").also(report)
    }
    fun restore(files: List<Media>, checkpoint: () -> Unit, report: (Progress) -> Unit): Progress {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        val phoneFiles = phone(true)
        val originals = BackupCandidates(phoneFiles, Media::size)
        val names = phoneFiles.mapTo(mutableSetOf()) { it.name.lowercase(Locale.ROOT) }
        val records = manifest(checkpoint).distinctBy { it.optString("relativePath") }.associateBy { it.optString("relativePath") }
        var p = Progress("Restoring", total = files.size, totalBytes = files.sumOf { it.size })
        for (m in files) {
            checkpoint(); p = p.copy(current = m.name); report(p)
            var pending: Uri? = null
            try {
                val h = hash(m, checkpoint, buffer)
                val record = records[m.path]
                check(record?.optBoolean("verified") == true && record.optString("sha256") == h && record.optLong("size", -1) == m.size) {
                    "USB file has no valid verification record"
                }
                if (originals.find(m.size, h) { hash(it, checkpoint, buffer) } == null) {
                    val name = availableName(m.name, names)
                    val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, m.mime); put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/"); put(MediaStore.MediaColumns.IS_PENDING, 1); put("datetaken", record.optLong("captureDate", m.date)) }
                    val collection = if (m.video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    val target = cr.insert(collection, values) ?: error("Cannot create phone file"); pending = target
                    check(copy(m, target, buffer, checkpoint) { n -> p = p.copy(bytes = p.bytes + n); report(p) } == h && hash(m.copy(uri = target), checkpoint, buffer) == h) { "Restore validation failed" }
                    cr.update(target, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    pending = null; names.add(name.lowercase(Locale.ROOT)); originals.add(m.copy(uri = target), h); p = p.copy(copied = p.copied + 1)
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
fun uniqueName(name: String, existing: Set<String>): String =
    availableName(name, existing.mapTo(hashSetOf()) { it.lowercase(Locale.ROOT) })

private fun availableName(name: String, names: Set<String>): String {
    var n = name; var i = 1
    val base = name.substringBeforeLast('.', name); val ext = if ('.' in name) "." + name.substringAfterLast('.') else ""
    while (n.lowercase(Locale.ROOT) in names) n = "$base (${i++})$ext"
    return n
}
// Until the verification record is written, the transfer owns either its
// temporary document or its renamed destination and must roll it back on error.
internal fun <T, R> backupTransaction(
    temporary: T,
    discard: (T) -> Unit,
    transfer: ((T) -> Unit) -> R,
): R {
    var pending = temporary
    var complete = false
    try {
        val result = transfer { pending = it }
        complete = true
        return result
    } finally {
        if (!complete) runCatching { discard(pending) }
    }
}

private const val COPY_BUFFER_SIZE = 256 * 1024

fun sha256(input: InputStream, checkpoint: () -> Unit = {}): String =
    streamDigest(input, ByteArray(COPY_BUFFER_SIZE), checkpoint)

private fun streamDigest(input: InputStream, buffer: ByteArray, checkpoint: () -> Unit, onRead: (Int) -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256")
    while (true) {
        checkpoint()
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
        onRead(count)
    }
    val digits = "0123456789abcdef"
    return buildString(64) {
        for (byte in digest.digest()) {
            val value = byte.toInt() and 255
            append(digits[value ushr 4])
            append(digits[value and 15])
        }
    }
}
