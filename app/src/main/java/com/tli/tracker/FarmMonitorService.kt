package com.tli.tracker

import android.app.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import kotlinx.coroutines.*
import rikka.shizuku.Shizuku

class FarmMonitorService : Service() {
    companion object {
        const val PREFS_NAME = "tli_tracker_prefs"
        const val KEY_LOG_PATH = "custom_log_path"
        const val DEFAULT_LOG_PATH = "/storage/emulated/0/Android/data/com.xd.TLglobalTap/files/UE4Game/Torchlight/Torchlight/Saved/Logs/UE_game.log"
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var logReaderService: ILogReaderService? = null
    private val tracker = MapTrackerAndExporter()
    private var lastOffset = 0L

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName("com.tli.tracker", LogReaderService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("log_reader")
        .debuggable(false)
        .version(1)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            logReaderService = ILogReaderService.Stub.asInterface(service)
            startPollingLog()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            logReaderService = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        PriceRepository.init(this)
        startForegroundNotification()
        Shizuku.bindUserService(userServiceArgs, connection)
    }

    private fun resolveLogPath(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPath = prefs.getString(KEY_LOG_PATH, DEFAULT_LOG_PATH) ?: DEFAULT_LOG_PATH

        val check = logReaderService?.readNewLogLines(savedPath, Long.MAX_VALUE)
        val fileLen = check?.getOrNull(1)?.toLongOrNull() ?: 0L
        if (fileLen > 0L) return savedPath

        val autoFound = logReaderService?.findLogFilePath() ?: ""
        if (autoFound.isNotEmpty()) {
            prefs.edit().putString(KEY_LOG_PATH, autoFound).apply()
            return autoFound
        }
        return savedPath
    }

    private fun startPollingLog() {
        serviceScope.launch {
            val activeLogPath = resolveLogPath()

            val initResult = logReaderService?.readNewLogLines(activeLogPath, Long.MAX_VALUE)
            if (initResult != null && initResult.size >= 2) {
                lastOffset = initResult[1].toLongOrNull() ?: 0L
            }

            while (isActive) {
                try {
                    val res = logReaderService?.readNewLogLines(activeLogPath, lastOffset)
                    if (res != null && res.size >= 2) {
                        val newText = res[0]
                        val newOffset = res[1].toLongOrNull() ?: lastOffset
                        if (newText.isNotEmpty()) {
                            tracker.processLogChunk(newText)
                        }
                        lastOffset = newOffset
                    }
                } catch (_: Exception) {
                }
                delay(1500)
            }
        }
    }

    private fun startForegroundNotification() {
        val channelId = "tli_farm_channel"
        val channel = NotificationChannel(channelId, "TLI Farm Tracker", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("TLI Farm Tracker đang chạy")
            .setContentText("Đọc log com.xd.TLglobalTap & xuất Download/TLI_Farm_Log.txt")
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .build()

        startForeground(1, notification)
    }

    override fun onDestroy() {
        tracker.exportMapToTxt()
        serviceScope.cancel()
        Shizuku.unbindUserService(userServiceArgs, connection, true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
