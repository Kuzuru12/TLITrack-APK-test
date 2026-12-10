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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PriceRepository.init(this)

        val prefs = getSharedPreferences(FarmMonitorService.PREFS_NAME, Context.MODE_PRIVATE)
        val currentPath = prefs.getString(FarmMonitorService.KEY_LOG_PATH, FarmMonitorService.DEFAULT_LOG_PATH)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
        }

        val statusText = TextView(this).apply { text = "Đang đồng bộ bảng giá..." }
        val pathLabel = TextView(this).apply {
            text = "Đường dẫn UE_game.log (Tự tìm hoặc sửa tay):"
            setPadding(0, 16, 0, 4)
        }
        pathBox = EditText(this).apply {
            setText(currentPath)
            textSize = 12f
        }
        val btnSavePath = Button(this).apply { text = "Lưu đường dẫn" }
        val btnToggle = Button(this).apply { text = "Bắt đầu theo dõi (Hiện bảng nổi)" }
        searchBox = EditText(this).apply { hint = "Tìm tên vật phẩm hoặc ID (VD: 100300, 394006)..." }
        val scrollView = ScrollView(this)
        resultText = TextView(this).apply { setPadding(0, 16, 0, 16) }

        scrollView.addView(resultText)
        layout.addView(statusText)
        layout.addView(pathLabel)
        layout.addView(pathBox)
        layout.addView(btnSavePath)
        layout.addView(btnToggle)
        layout.addView(searchBox)
        layout.addView(scrollView)
        setContentView(layout)

        checkStoragePermission()

        btnSavePath.setOnClickListener {
            val newPath = pathBox.text.toString().trim()
            if (newPath.isNotEmpty()) {
                prefs.edit().putString(FarmMonitorService.KEY_LOG_PATH, newPath).apply()
                Toast.makeText(this, "Đã lưu đường dẫn log mới!", Toast.LENGTH_SHORT).show()
            }
        }

        lifecycleScope.launch {
            val ok = PriceRepository.syncFromCommunity()
            statusText.text = if (ok) {
                "Sẵn sàng (${PriceRepository.nameMap.size} vật phẩm). Tự cập nhật giá chợ."
            } else {
                "Chế độ Offline (Dùng bảng giá đã lưu trên máy)."
            }
            refreshSearchList()
        }

        searchBox.addTextChangedListener { refreshSearchList() }

        btnToggle.setOnClickListener {
            if (!isRunning) {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "Vui lòng cấp quyền Hiển thị trên ứng dụng khác!", Toast.LENGTH_LONG).show()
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
