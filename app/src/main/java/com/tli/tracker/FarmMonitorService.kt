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

    private var isTouchLocked = false
    private var overlayParams: WindowManager.LayoutParams? = null
    private var lockButtonView: TextView? = null

    private fun setupFloatingOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#B3121212")) // Nền tối bán trong suốt (70%) nhìn xuyên được map
            cornerRadius = 14f
            setStroke(1, Color.parseColor("#FFB300"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(14, 10, 14, 10)
        }

        // Thanh tiêu đề nằm ngang gồm Tên + Nút Khóa + Nút Thu gọn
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

        val lockBtn = TextView(this).apply {
            text = "[🔒 Khóa]"
            setTextColor(Color.parseColor("#81C784"))
            textSize = 10f
            setPadding(8, 2, 8, 2)
            setOnClickListener {
                setOverlayTouchLock(true)
            }
        }
        lockButtonView = lockBtn

        val toggleBtn = TextView(this).apply {
            text = "[Thu gọn]"
            setTextColor(Color.parseColor("#4FC3F7"))
            textSize = 10f
            setPadding(8, 2, 4, 2)
        }

        val bodyText = TextView(this).apply {
            text = tracker.getOverlayDisplayText()
            setTextColor(Color.WHITE)
            textSize = 10f // Cỡ chữ nhỏ gọn hơn để không che màn hình
            setPadding(0, 6, 0, 0)
            maxLines = 12  // Giới hạn tối đa 12 dòng để không tràn màn hình
        }
        contentTextView = bodyText

        toggleBtn.setOnClickListener {
            isCollapsed = !isCollapsed
            bodyText.visibility = if (isCollapsed) View.GONE else View.VISIBLE
            toggleBtn.text = if (isCollapsed) "[Mở rộng]" else "[Thu gọn]"
        }

        headerRow.addView(titleText)
        headerRow.addView(lockBtn)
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
            x = 20
            y = 80
        }
        overlayParams = params

        // Chỉ cho phép kéo thả khi chạm vào thanh tiêu đề (tránh chạm nhầm vào bảng số liệu)
        headerRow.setOnTouchListener(object : View.OnTouchListener {
            private var initX = 0
            private var initY = 0
    private var isTouchLocked = false
    private var overlayParams: WindowManager.LayoutParams? = null
    private var lockView: TextView? = null
    private var lockParams: WindowManager.LayoutParams? = null

    private fun setupFloatingOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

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
            maxLines = 12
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
            x = 20
            y = 115 // Nằm ngay bên dưới nút khóa 1 khoảng nhỏ
        }
        overlayParams = params

        // Tạo cửa sổ nút Khóa/Mở khóa độc lập ngay phía trên khung Track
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
            setOnClickListener {
                setOverlayTouchLock(!isTouchLocked)
            }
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
            x = 20
            y = 75
        }
        lockParams = lParams

        // Kéo thả đồng bộ cả nút khóa và khung bảng số liệu khi chưa khóa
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
                        val newX = initX + (event.rawX - touchX).toInt()
                        val newY = initY + (event.rawY - touchY).toInt()
                        params.x = newX
                        params.y = newY
                        lParams.x = newX
                        lParams.y = newY - 40
                        try {
                            windowManager?.updateViewLayout(overlayView, params)
                            windowManager?.updateViewLayout(lockView, lParams)
                        } catch (_: Exception) {}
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
            // Bật xuyên thấu cho toàn bộ khung bảng số liệu
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            overlayView?.alpha = 0.6f
            lockView?.text = "🔒 Mở khóa"
            lockView?.setTextColor(Color.parseColor("#FF8A65"))
        } else {
            // Tắt xuyên thấu để kéo thả hoặc bấm Thu gọn
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            overlayView?.alpha = 1.0f
            lockView?.text = "🔓 Khóa chạm"
            lockView?.setTextColor(Color.parseColor("#81C784"))
        }
        try {
            windowManager?.updateViewLayout(overlayView, params)
        } catch (_: Exception) {}
    }
    private fun setOverlayTouchLock(lock: Boolean) {
        isTouchLocked = lock
        val params = overlayParams ?: return
        if (lock) {
            // Thêm cờ FLAG_NOT_TOUCHABLE để mọi cú chạm xuyên thẳng xuống game
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            overlayView?.alpha = 0.65f
            lockButtonView?.text = "[Đã khóa - Kéo thanh TB để mở]"
            lockButtonView?.setTextColor(Color.parseColor("#FF8A65"))
        } else {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            overlayView?.alpha = 1.0f
            lockButtonView?.text = "[🔒 Khóa]"
            lockButtonView?.setTextColor(Color.parseColor("#81C784"))
        }
        try {
            windowManager?.updateViewLayout(overlayView, params)
        } catch (_: Exception) {}
    }

        override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "ACTION_UNLOCK_OVERLAY") {
            setOverlayTouchLock(false)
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

        val unlockIntent = Intent(this, FarmMonitorService::class.java).apply {
            action = "ACTION_UNLOCK_OVERLAY"
        }
        val pendingUnlock = PendingIntent.getService(
            this, 0, unlockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, channelId)
            .setContentTitle("TLI Farm Tracker đang chạy")
            .setContentText("Nhấn vào đây để MỞ KHÓA thao tác chạm Popup")
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentIntent(pendingUnlock)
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
