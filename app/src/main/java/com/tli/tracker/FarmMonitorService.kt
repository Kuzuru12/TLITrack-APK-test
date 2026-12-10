package com.tli.tracker

import android.app.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.*
import rikka.shizuku.Shizuku

class FarmMonitorService : Service() {
    companion object {
        const val PREFS_NAME = "tli_tracker_prefs"
        const val KEY_LOG_PATH = "custom_log_path"
        const val DEFAULT_LOG_PATH = "/storage/emulated/0/Android/data/com.xd.TLglobalTap/files/UE4Game/Torchlight/Torchlight/Saved/Logs/UE_game.log"
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private var logReaderService: ILogReaderService? = null
    private var lastOffset = 0L

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var contentTextView: TextView? = null
    private var isCollapsed = false

    private val tracker = MapTrackerAndExporter { updatedText ->
        mainHandler.post {
            contentTextView?.text = updatedText
        }
    }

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
        if (Settings.canDrawOverlays(this)) {
            try {
                setupFloatingOverlay()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        tryBindShizuku()
    }

    private fun tryBindShizuku() {
        try {
            if (Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                Shizuku.bindUserService(userServiceArgs, connection)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }


    private fun setupFloatingOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#CC121212"))
            cornerRadius = 20f
            setStroke(2, Color.parseColor("#FFB300"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(24, 16, 24, 16)
        }

        val headerText = TextView(this).apply {
            text = "TLI Farm (4 Map gần nhất) [Thu gọn]"
            setTextColor(Color.parseColor("#FFD54F"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
        }

        val bodyText = TextView(this).apply {
            text = tracker.getOverlayDisplayText()
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(0, 8, 0, 0)
        }
        contentTextView = bodyText

        container.addView(headerText)
        container.addView(bodyText)
        overlayView = container

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 120
        }
        
        container.setOnTouchListener(object : View.OnTouchListener {
            private var initX = 0
            private var initY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var moved = false

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x
                        initY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) > 6 || kotlin.math.abs(dy) > 6) moved = true
                        params.x = initX + dx
                        params.y = initY + dy
                        windowManager?.updateViewLayout(overlayView, params)
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            isCollapsed = !isCollapsed
                            bodyText.visibility = if (isCollapsed) View.GONE else View.VISIBLE
                            headerText.text = if (isCollapsed) "TLI Farm [+]" else "TLI Farm (4 Map gần nhất) [Thu gọn]"
                        }
                        return true
                    }
                }
                return false
            }
        })

        windowManager?.addView(overlayView, params)
    }

    private fun resolveLogPath(): String {
        private fun resolveLogPath(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPath = prefs.getString(KEY_LOG_PATH, DEFAULT_LOG_PATH) ?: DEFAULT_LOG_PATH

        return try {
            val check = logReaderService?.readNewLogLines(savedPath, Long.MAX_VALUE)
            val fileLen = check?.getOrNull(1)?.toLongOrNull() ?: 0L
            if (fileLen > 0L) return savedPath

            val autoFound = logReaderService?.findLogFilePath() ?: ""
            if (autoFound.isNotEmpty()) {
                prefs.edit().putString(KEY_LOG_PATH, autoFound).apply()
                return autoFound
            }
            savedPath
        } catch (e: Exception) {
            e.printStackTrace()
            savedPath
        }
    }
    }
    private fun startPollingLog() {
        serviceScope.launch {
            val activeLogPath = resolveLogPath()
            try {
                val initResult = logReaderService?.readNewLogLines(activeLogPath, Long.MAX_VALUE)
                if (initResult != null && initResult.size >= 2) {
                    lastOffset = initResult[1].toLongOrNull() ?: 0L
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            while (isActive) {
                try {
                    val reader = logReaderService
                    if (reader == null) {
                        tryBindShizuku()
                    } else {
                        val res = reader.readNewLogLines(activeLogPath, lastOffset)
                        if (res != null && res.size >= 2) {
                            val newText = res[0]
                            val newOffset = res[1].toLongOrNull() ?: lastOffset
                            if (newText.isNotEmpty()) tracker.processLogChunk(newText)
                            lastOffset = newOffset
                        }
                    }
                } catch (e: android.os.DeadObjectException) {
                    logReaderService = null
                    tryBindShizuku()
                } catch (_: Exception) {}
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
            .setContentText("Hiển thị 4 map gần nhất & xuất TLI_Farm_Log.txt")
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .build()

        startForeground(1, notification)
    }

    override fun onDestroy() {
        tracker.exportMapToTxt()
        if (overlayView != null) {
            windowManager?.removeView(overlayView)
            overlayView = null
        }
        serviceScope.cancel()
        Shizuku.unbindUserService(userServiceArgs, connection, true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
