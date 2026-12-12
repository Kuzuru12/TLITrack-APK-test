package com.tli.tracker

import android.annotation.SuppressLint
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
import kotlin.math.abs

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

    private var isTouchLocked = false
    private var overlayParams: WindowManager.LayoutParams? = null
    private var lockView: TextView? = null
    private var lockParams: WindowManager.LayoutParams? = null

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

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#B3121212"))
            cornerRadius = 14f
            setStroke(1, Color.parseColor("#FFB300"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(14, 10, 14, 10)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleText = TextView(this).apply {
            text = "TLI Farm "
            setTextColor(Color.parseColor("#FFD54F"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
        }

        val toggleBtn = TextView(this).apply {
            text = "[Thu gọn]"
            setTextColor(Color.parseColor("#4FC3F7"))
            textSize = 10f
            setPadding(8, 2, 4, 2)
        }

        val bodyText = TextView(this).apply {
            text = tracker.getOverlayDisplayText()
            setTextColor(Color.WHITE)
            textSize = 10f
            setPadding(0, 6, 0, 0)
            maxLines = 15
        }
        contentTextView = bodyText

        toggleBtn.setOnClickListener {
            if (!isTouchLocked) {
                isCollapsed = !isCollapsed
                bodyText.visibility = if (isCollapsed) View.GONE else View.VISIBLE
                toggleBtn.text = if (isCollapsed) "[Mở rộng]" else "[Thu gọn]"
            }
        }

        headerRow.addView(titleText)
        headerRow.addView(toggleBtn)
        container.addView(headerRow)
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
            x = prefs.getInt("overlay_x", 20)
            y = prefs.getInt("overlay_y", 115)
        }
        overlayParams = params
        // Nút Khóa/Mở khóa độc lập, có thể kéo đi bất cứ đâu trên màn hình
        val lockBg = GradientDrawable().apply {
            setColor(Color.parseColor("#CC1E1E1E"))
            cornerRadius = 12f
            setStroke(1, Color.parseColor("#81C784"))
        }

        val floatingLockBtn = TextView(this).apply {
            text = "🔓 Khóa chạm"
            setTextColor(Color.parseColor("#81C784"))
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            background = lockBg
            setPadding(12, 6, 12, 6)
        }
        lockView = floatingLockBtn

        val lParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("lock_x", 20)
            y = prefs.getInt("lock_y", 75)
        }
        lockParams = lParams

        // Xử lý kéo thả tự do + bấm để khóa/mở khóa cho nút khóa
        floatingLockBtn.setOnTouchListener(object : View.OnTouchListener {
            private var initX = 0
            private var initY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var isDragging = false

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = lParams.x
                        initY = lParams.y
                        touchX = event.rawX
                        touchY = event.rawY
                        isDragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (abs(dx) > 10 || abs(dy) > 10) {
                            isDragging = true
                            lParams.x = initX + dx
                            lParams.y = initY + dy
                            try {
                                windowManager?.updateViewLayout(lockView, lParams)
                            } catch (_: Exception) {}
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (isDragging) {
                            prefs.edit().putInt("lock_x", lParams.x).putInt("lock_y", lParams.y).apply()
                        } else {
                            setOverlayTouchLock(!isTouchLocked)
                        }
                        return true
                    }
                }
                return false
            }
        })

        // Kéo thả khung bảng số liệu độc lập khi đang mở khóa
        headerRow.setOnTouchListener(object : View.OnTouchListener {
            private var initX = 0
            private var initY = 0
            private var touchX = 0f
            private var touchY = 0f

            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                if (isTouchLocked) return false
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x
                        initY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initX + (event.rawX - touchX).toInt()
                        params.y = initY + (event.rawY - touchY).toInt()
                        try {
                            windowManager?.updateViewLayout(overlayView, params)
                        } catch (_: Exception) {}
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        prefs.edit().putInt("overlay_x", params.x).putInt("overlay_y", params.y).apply()
                        return true
                    }
                }
                return false
            }
        })

        try {
            windowManager?.addView(overlayView, params)
            windowManager?.addView(lockView, lParams)
        } catch (_: Exception) {}
    }

    private fun setOverlayTouchLock(lock: Boolean) {
        isTouchLocked = lock
        val params = overlayParams ?: return
        if (lock) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            overlayView?.alpha = 0.6f
            lockView?.text = "🔒 Mở khóa"
            lockView?.setTextColor(Color.parseColor("#FF8A65"))
        } else {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            overlayView?.alpha = 1.0f
            lockView?.text = "🔓 Khóa chạm"
            lockView?.setTextColor(Color.parseColor("#81C784"))
        }
        try {
            windowManager?.updateViewLayout(overlayView, params)
        } catch (_: Exception) {}
    }

        override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "ACTION_UNLOCK_OVERLAY" -> {
                setOverlayTouchLock(false)
            }
            "ACTION_STOP_TRACKER" -> {
                // Dừng dịch vụ nền -> Tự động kích hoạt onDestroy() để lưu nốt map hiện tại và tắt cả 2 cửa sổ nổi
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }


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
                            if (newText.isNotEmpty()){
                            tracker.processLogChunk(newText)
                            }
                            tracker.onTick()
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
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
        // Lệnh 1: Nhấn vào thân thông báo -> Mở khóa thao tác chạm Popup
        val unlockIntent = Intent(this, FarmMonitorService::class.java).apply {
            action = "ACTION_UNLOCK_OVERLAY"
        }
        val pendingUnlock = PendingIntent.getService(
            this, 0, unlockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Lệnh 2: Nhấn vào nút "Tắt Tracker" -> Dừng toàn bộ Tracker & gỡ Overlay
        val stopIntent = Intent(this, FarmMonitorService::class.java).apply {
            action = "ACTION_STOP_TRACKER"
        }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopAction = Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            "Tắt Tracker",
            pendingStop
        ).build()

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("TLI Farm Tracker đang chạy")
            .setContentText("Nhấn vào đây để MỞ KHÓA Popup | Hoặc bấm Tắt Tracker")
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentIntent(pendingUnlock)
            .addAction(stopAction)
            .setOngoing(true)
            .build()

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                1,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(1, notification)
        }
    }

    override fun onDestroy() {
        if (lockView != null) {
            try {
                windowManager?.removeView(lockView)
            } catch (_: Exception) {}
            lockView = null
        }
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
