package com.tli.tracker

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.WindowManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {
    private var isRunning = false
    private lateinit var resultText: TextView
    private lateinit var searchBox: EditText
    private lateinit var pathBox: EditText
    private lateinit var urlBox: EditText
    private lateinit var statusText: TextView

    private val pickFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val count = PriceRepository.importFromUri(this, uri)
            refreshSearchList()
            Toast.makeText(this, "Đã nạp $count mục dữ liệu!", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Khóa đứng màn hình, không cho bàn phím đẩy/nảy giao diện lên
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)

        PriceRepository.init(this)

        val prefs = getSharedPreferences(FarmMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val currentPath = prefs.getString(FarmMonitorService.KEY_LOG_PATH, FarmMonitorService.DEFAULT_LOG_PATH)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
        }

        statusText = TextView(this).apply {
            text = "Đang đồng bộ bảng giá..."
            textSize = 12f
        }

        // 1. Thanh chọn chế độ chơi: Normal / Hardcore / SSF
        val modeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, 8, 0, 8)
        }
        val rbNormal = RadioButton(this).apply { text = "Normal"; id = 101 }
        val rbHardcore = RadioButton(this).apply { text = "Hardcore"; id = 102 }
        val rbSsf = RadioButton(this).apply { text = "SSF"; id = 103 }
        modeGroup.addView(rbNormal)
        modeGroup.addView(rbHardcore)
        modeGroup.addView(rbSsf)

        when (PriceRepository.getGameMode()) {
            GameMode.NORMAL -> modeGroup.check(101)
            GameMode.HARDCORE -> modeGroup.check(102)
            GameMode.SSF -> modeGroup.check(103)
        }

        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            val selectedMode = when (checkedId) {
                102 -> GameMode.HARDCORE
                103 -> GameMode.SSF
                else -> GameMode.NORMAL
            }
            PriceRepository.setGameMode(selectedMode)
            refreshSearchList()
            runAutoSync()
        }

        // 2. Nút bật/tắt bảng nổi & Ô tìm kiếm đặt cố định phía trên để không bị bàn phím che/đẩy
        val btnToggle = Button(this).apply { text = "Bắt đầu theo dõi (Hiện bảng nổi)" }
        searchBox = EditText(this).apply {
            hint = "Tìm tên vật phẩm hoặc ID (VD: 100300, Flame)..."
            isSingleLine = true
        }

        val scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1.0f // Chiếm phần không gian linh hoạt ở giữa
            )
        }
        resultText = TextView(this).apply { setPadding(0, 8, 0, 8) }
        scrollView.addView(resultText)

        // 3. Khu vực cấu hình file & link (Gọn gàng phía dưới)
        val btnPickFile = Button(this).apply {
            text = "📂 Chọn tệp Giá / Tên (.json, .txt)"
            setOnClickListener {
                pickFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }

        urlBox = EditText(this).apply {
            setText(PriceRepository.getSavedPriceUrl())
            textSize = 11f
            isSingleLine = true
            hint = "Link JSON giá..."
        }
        val btnSyncUrl = Button(this).apply { text = "Lưu link & Đồng bộ giá ngay" }

        pathBox = EditText(this).apply {
            setText(currentPath)
            textSize = 11f
            isSingleLine = true
            hint = "Đường dẫn UE_game.log..."
        }
        val btnSavePath = Button(this).apply { text = "Lưu đường dẫn log" }

        layout.addView(statusText)
        layout.addView(modeGroup)
        layout.addView(btnToggle)
        layout.addView(searchBox)
        layout.addView(scrollView)
        layout.addView(btnPickFile)
        layout.addView(urlBox)
        layout.addView(btnSyncUrl)
        layout.addView(pathBox)
        layout.addView(btnSavePath)
        setContentView(layout)

        checkStoragePermission()
        runAutoSync()

        btnSavePath.setOnClickListener {
            val newPath = pathBox.text.toString().trim()
            if (newPath.isNotEmpty()) {
                prefs.edit().putString(FarmMonitorService.KEY_LOG_PATH, newPath).apply()
                Toast.makeText(this, "Đã lưu đường dẫn log mới!", Toast.LENGTH_SHORT).show()
            }
        }

        btnSyncUrl.setOnClickListener {
            PriceRepository.savePriceUrl(urlBox.text.toString())
            runAutoSync()
        }

        searchBox.addTextChangedListener { refreshSearchList() }

        btnToggle.setOnClickListener {
            if (!isRunning) {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "Vui lòng cấp quyền Xuất hiện trên cùng!", Toast.LENGTH_LONG).show()
                    val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    startActivity(intent)
                    return@setOnClickListener
                }
                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    Shizuku.requestPermission(1001)
                    return@setOnClickListener
                }
                startForegroundService(Intent(this, FarmMonitorService::class.java))
                isRunning = true
                btnToggle.text = "Dừng & Đóng bảng nổi"
                Toast.makeText(this, "Đã bật bảng nổi 4 map gần nhất!", Toast.LENGTH_SHORT).show()
            } else {
                stopService(Intent(this, FarmMonitorService::class.java))
                isRunning = false
                btnToggle.text = "Bắt đầu theo dõi (Hiện bảng nổi)"
                refreshSearchList()
                Toast.makeText(this, "Đã dừng và lưu file TLI_Farm_Log.txt!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun runAutoSync() {
        val modeLabel = PriceRepository.getGameMode().label
        statusText.text = "Đang đồng bộ giá [$modeLabel]..."
        lifecycleScope.launch {
            val (ok, count) = PriceRepository.syncFromPCShare()
            statusText.text = if (ok) {
                "✅ [$modeLabel] Cập nhật $count món (${PriceRepository.lastSyncDebugInfo})"
            } else {
                "⚠️ ${PriceRepository.lastSyncDebugInfo}"
            }
            refreshSearchList()
        }
    }

    override fun onResume() {
        super.onResume()
        val prefs = getSharedPreferences(FarmMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        pathBox.setText(prefs.getString(FarmMonitorService.KEY_LOG_PATH, FarmMonitorService.DEFAULT_LOG_PATH))
        refreshSearchList()
    }

    private fun refreshSearchList() {
        val list = PriceRepository.searchItems(searchBox.text.toString()).take(30)
        resultText.text = list.joinToString("\n\n") { "• ${it.name} [${it.id}]\n   Giá: ${it.priceFe} FE" }
    }

    private fun checkStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }
}
