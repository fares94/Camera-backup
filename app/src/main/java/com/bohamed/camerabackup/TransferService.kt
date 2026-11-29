package com.bohamed.camerabackup

import android.app.*
import android.content.*
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import android.Manifest
import android.content.pm.PackageManager

object Transfer {
    val progress = MutableStateFlow<Progress?>(null)
    val busy = MutableStateFlow(false)
    val paused = MutableStateFlow(false)
    @Volatile var cancel = false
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
        Transfer.cancel = false; Transfer.paused.value = false; Transfer.busy.value = true; Transfer.progress.value = Progress("Preparing")
        job = scope.launch {
            val engine = BackupEngine(this@TransferService)
            val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CameraBackup:transfer")
            wake.acquire(21_600_000L)
            var lastDriveCheck = 0L
            val check = {
                if (Transfer.cancel || !isActive) throw Cancelled()
                while (Transfer.paused.value) {
                    if (wake.isHeld) wake.release()
                    if (Transfer.cancel || !isActive) throw Cancelled()
                    Thread.sleep(100)
                }
                if (!wake.isHeld) wake.acquire(21_600_000L)
                if (SystemClock.elapsedRealtime() - lastDriveCheck > 300L) {
                    if (engine.drive() == null) throw IllegalStateException("USB disconnected")
                    lastDriveCheck = SystemClock.elapsedRealtime()
                }
            }
            var lastNotify = 0L
            val report: (Progress) -> Unit = { p ->
                Transfer.progress.value = p
                if (SystemClock.elapsedRealtime() - lastNotify > 1000) { nm.notify(51, notification(p)); lastNotify = SystemClock.elapsedRealtime() }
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
                val p = Transfer.progress.value ?: Progress()
                report(p.copy(status = if (e is Cancelled) "Cancelled" else "Interrupted", errors = p.errors + (e.message ?: "Transfer failed")))
            } finally {
                if (wake.isHeld) wake.release()
                Transfer.busy.value = false; Transfer.paused.value = false
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
                notifyAction(this@TransferService, "Camera Backup", Transfer.progress.value?.status ?: "Finished")
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { Transfer.cancel = true; scope.cancel(); super.onDestroy() }
    override fun onTimeout(startId: Int, fgsType: Int) { Transfer.cancel = true; stopSelf() }
}
class DriveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val engine = BackupEngine(context)
        if (intent.action == Intent.ACTION_MEDIA_MOUNTED && !Transfer.busy.value && engine.prefs.getBoolean("auto", true) && engine.selectConnected()) {
            if (engine.drive()?.writable == true && battery(context) !in 0..29 && mediaGranted(context, engine.prefs.getBoolean("videos", false))) {
                val started = runCatching { context.startForegroundService(Intent(context, TransferService::class.java).putExtra("mode", "sync")) }.isSuccess
                if (started) return
            }
            notifyAction(context, if (battery(context) in 0..29) "Low battery" else "USB drive connected", "Open Camera Backup to sync new camera media.")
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
