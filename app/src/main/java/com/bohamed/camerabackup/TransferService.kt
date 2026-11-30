package com.bohamed.camerabackup

import android.app.*
import android.content.*
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import android.Manifest
import android.content.pm.PackageManager

object Transfer {
    val progress = MutableStateFlow<Progress?>(null)
    val busy = MutableStateFlow(false)
    val paused = MutableStateFlow(false)
    val cancelled = MutableStateFlow(false)
    @Volatile var restoreSelection = emptyList<Media>()
}
fun battery(context: Context): Int = context.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
fun notifyAction(context: Context, title: String, message: String, id: Int = 52) {
    if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val nm = context.getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel("backup", "Camera Backup", NotificationManager.IMPORTANCE_LOW))
    val pi = PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    nm.notify(id, Notification.Builder(context, "backup").setSmallIcon(android.R.drawable.ic_menu_upload).setContentTitle(title).setContentText(message).setContentIntent(pi).setAutoCancel(true).build())
}
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (job?.isActive == true) return START_NOT_STICKY
        val mode = intent?.getStringExtra("mode") ?: "sync"
        if ((mode == "sync" || mode == "manual") && battery(this) in 0..29 && intent?.getBooleanExtra("approved", false) != true) {
            notifyAction(this, "Low battery", "Charge your phone before starting backup."); stopSelf(); return START_NOT_STICKY
        }
        val documents = intent?.clipData?.let { clips -> (0 until clips.itemCount).mapNotNull { clips.getItemAt(it).uri } }.orEmpty()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("backup", "Camera Backup", NotificationManager.IMPORTANCE_LOW))
        fun notification(p: Progress?) = Notification.Builder(this, "backup").setSmallIcon(android.R.drawable.ic_menu_upload).setContentTitle(p?.title ?: "Camera Backup").setContentText(p?.current ?: "Preparing transfer").setProgress(p?.total ?: 0, p?.done ?: 0, p?.total == null || p.total == 0).setOngoing(true).setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
        startForeground(51, notification(null))
        Transfer.cancelled.value = false; Transfer.paused.value = false; Transfer.busy.value = true; Transfer.progress.value = Progress("Preparing")
        job = scope.launch {
            val application = this@TransferService
            val engine = BackupEngine(application, BackupEngine(application).tree)
            val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CameraBackup:transfer")
            wake.setReferenceCounted(false)
            var lastDriveCheck = 0L
            val check = {
                if (Transfer.cancelled.value || !isActive) throw Cancelled()
                if (Transfer.paused.value) {
                    if (wake.isHeld) wake.release()
                    runBlocking {
                        combine(Transfer.paused, Transfer.cancelled) { paused, cancelled -> !paused || cancelled }.first { it }
                    }
                    if (Transfer.cancelled.value || !isActive) throw Cancelled()
                    lastDriveCheck = 0
                }
                if (!wake.isHeld) wake.acquire(21_600_000L)
                val now = SystemClock.elapsedRealtime()
                if (lastDriveCheck == 0L || now - lastDriveCheck >= 1000L) {
                    check(engine.connected()) { "USB disconnected" }
                    lastDriveCheck = now
                }
            }
            var latest = Progress("Preparing")
            var lastUpdate = 0L
            var lastNotify = 0L
            val report: (Progress) -> Unit = { p ->
                latest = p
                val now = SystemClock.elapsedRealtime()
                if (p.status != "Running" || now - lastUpdate >= 200L) {
                    Transfer.progress.value = p
                    lastUpdate = now
                }
                if (now - lastNotify >= 1000L) {
                    nm.notify(51, notification(p))
                    lastNotify = now
                }
            }
            try {
                when (mode) {
                    "verify" -> engine.verify(check, report)
                    "restore" -> engine.restore(Transfer.restoreSelection, check, report)
                    "manual" -> {
                        check(documents.isNotEmpty()) { "No files selected" }
                        if (engine.sync(check, report, documents).status == "Completed") scheduleReminder(this@TransferService)
                    }
                    else -> engine.sync(check, report).also { if (it.status == "Completed") scheduleReminder(this@TransferService) }
                }
            } catch(e: Exception) {
                val p = latest
                report(p.copy(status = if (e is Cancelled) "Cancelled" else "Interrupted", errors = p.errors + (e.message ?: "Transfer failed")))
            } finally {
                if (wake.isHeld) wake.release()
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    Transfer.restoreSelection = emptyList()
                    Transfer.busy.value = false
                    Transfer.paused.value = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    notifyAction(this@TransferService, "Camera Backup", Transfer.progress.value?.status ?: "Finished")
                }
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { Transfer.cancelled.value = true; scope.cancel(); super.onDestroy() }
    override fun onTimeout(startId: Int, fgsType: Int) { Transfer.cancelled.value = true; stopSelf() }
}
class DriveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MEDIA_MOUNTED || Transfer.busy.value) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val engine = BackupEngine(context)
                if (!engine.prefs.getBoolean("auto", true)) return@launch
                val drive = engine.selectConnected() ?: return@launch
                if (Transfer.busy.value) return@launch
                val low = battery(context) in 0..29
                if (drive.writable && !low && mediaGranted(context, engine.prefs.getBoolean("videos", false))) {
                    val started = runCatching { context.startForegroundService(Intent(context, TransferService::class.java).putExtra("mode", "sync")) }.isSuccess
                    if (started) return@launch
                }
                notifyAction(context, if (low) "Low battery" else "USB drive connected", "Open Camera Backup to sync new camera media.")
            } catch (e: SecurityException) {
                android.util.Log.w("CameraBackup", "USB access was denied", e)
            } finally {
                pending.finish()
            }
        }
    }
}
fun scheduleReminder(context: Context) {
    val e = BackupEngine(context)
    val days = e.prefs.getInt("reminder", 0)
    val am = context.getSystemService(AlarmManager::class.java)
    val pi = PendingIntent.getBroadcast(context, 7, Intent(context, ReminderReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    am.cancel(pi)
    if (days > 0) {
        val now = System.currentTimeMillis()
        val last = e.prefs.getLong("last", now)
        val next = maxOf(now + 60_000, last + days * 86_400_000L)
        am.setInexactRepeating(AlarmManager.RTC_WAKEUP, next, days * 86_400_000L, pi)
    }
}
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        notifyAction(context, "Backup reminder", "Connect your USB drive to back up your camera media.", 53)
    }
}
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { scheduleReminder(context) }
}
