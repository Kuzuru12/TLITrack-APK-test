package com.tli.tracker

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.*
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
    androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
) { uri ->
    if (uri != null) {
        val count = PriceRepository.importFromUri(this, uri)
        refreshSearchList()
        Toast.makeText(this, "Đã nạp $count mục dữ liệu!", Toast.LENGTH_SHORT).show()
    }
}
 

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PriceRepository.init(this)

        val prefs = getSharedPreferences(FarmMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val currentPath = prefs.getString(FarmMonitorService.KEY_LOG_PATH, FarmMonitorService.DEFAULT_LOG_PATH)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
        }

        statusText = TextView(this).apply { text = "Đang đồng bộ bảng giá từ PC..." }

        // 1. Cấu hình đường dẫn UE_game.log
        val pathLabel = TextView(this).apply {
            text = "Đường dẫn UE_game.log:"
            setPadding(0, 12, 0, 4)
        }
        pathBox = EditText(this).apply {
            setText(currentPath)
            textSize = 11f
        }
        val btnSavePath = Button(this).apply { text = "Lưu đường dẫn log" }

        // 2. Cấu hình Link chia sẻ giá từ PC
        val urlLabel = TextView(this).apply {
            text = "Link JSON bảng giá chia sẻ từ PC:"
            setPadding(0, 12, 0, 4)
        }
        urlBox = EditText(this).apply {
            setText(PriceRepository.getSavedPriceUrl())
            textSize = 11f
        }
        val btnSyncUrl = Button(this).apply { text = "Lưu link & Đồng bộ giá PC ngay" }

        val btnPickFile = android.widget.Button(this).apply {
    text = "📂 Chọn tệp Giá / Tên (.json, .txt)"
    setOnClickListener {
        pickFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
    }
}
// Thêm nút này vào LinearLayout chính của MainActivity:
// rootLayout.addView(btnPickFile)

        // 3. Nút chạy bảng nổi & Tìm kiếm vật phẩm
        val btnToggle = Button(this).apply { text = "Bắt đầu theo dõi (Hiện bảng nổi)" }
        searchBox = EditText(this).apply { hint = "Tìm tên vật phẩm hoặc ID (VD: 100300, 394006)..." }
        val scrollView = ScrollView(this)
        resultText = TextView(this).apply { setPadding(0, 16, 0, 16) }

        scrollView.addView(resultText)
        layout.addView(statusText)
        layout.addView(pathLabel)
        layout.addView(pathBox)
        layout.addView(btnSavePath)
        layout.addView(urlLabel)
        layout.addView(urlBox)
        layout.addView(btnSyncUrl)
        layout.addView(btnPickFile)
        layout.addView(btnToggle)
        layout.addView(searchBox)
        layout.addView(scrollView)
        setContentView(layout)

        checkStoragePermission()

        // Tự động đồng bộ giá khi vừa mở ứng dụng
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
        statusText.text = "Đang tải bảng giá từ nguồn chia sẻ PC..."
        lifecycleScope.launch {
            val (ok, count) = PriceRepository.syncFromPCShare()
            statusText.text = if (ok) {
                "Đã tự động cập nhật $count vật phẩm từ PC!"
            } else {
                "Không tải được từ link PC (Đang dùng dữ liệu trên máy)."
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
