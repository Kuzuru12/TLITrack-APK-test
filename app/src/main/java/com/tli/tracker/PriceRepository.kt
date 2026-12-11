package com.tli.tracker

import android.content.Context
import android.os.Environment
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class ItemInfo(val id: String, val name: String, val priceFe: Double)

object PriceRepository {
    private const val PREFS_NAME = "tli_price_prefs"
    private const val KEY_PRICE_URL = "pc_price_url"
    private const val KEY_NAME_URL = "pc_name_url"

        // Nguồn giá cộng đồng mở từ ETor (SS14) + dự phòng tự động dò mùa
    val DEFAULT_PRICE_URL = "https://etor-beta.710421059.xyz/etor-api/api/prices-snapshot/1601"
    val ALT_PRICE_URL = "https://etor-beta.710421059.xyz/etor-api/api/prices-snapshot/1601"
    val DEFAULT_NAME_URL = "https://raw.githubusercontent.com/Apheliops/TLI-Blessing/main/items.json"

    private var itemList: List<ItemInfo> = emptyList()
    private val mutablePriceMap = mutableMapOf<String, Double>()
    private val mutableNameMap = mutableMapOf<String, String>()
    val nameMap: Map<String, String> get() = mutableNameMap

    var lastSyncDebugInfo: String = "Chưa đồng bộ"
        private set

    private var localPriceFile: File? = null
    private var localNameFile: File? = null
    private var appContext: Context? = null
    private val gson = Gson()

    fun init(context: Context) {
        appContext = context.applicationContext
        localPriceFile = File(context.filesDir, "custom_prices.json")
        localNameFile = File(context.filesDir, "custom_names.json")
        loadInternalPrices()
        importFromDownloadFolder()
        refreshItemList()
    }

    fun getSavedPriceUrl(): String {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs?.getString(KEY_PRICE_URL, DEFAULT_PRICE_URL) ?: DEFAULT_PRICE_URL
        return if (
            saved.contains("githubusercontent.comjulien") ||
            saved == "https://tlicompanion.com" ||
            saved == "https://githubusercontent.com"
        ) DEFAULT_PRICE_URL else saved
    }

    fun savePriceUrl(newUrl: String) {
        val cleanUrl = newUrl.trim()
        if (cleanUrl.isNotEmpty()) {
            val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs?.edit()?.putString(KEY_PRICE_URL, cleanUrl)?.apply()
        }
    }

    fun getPrice(itemId: String): Double {
        if (itemId == "100300") return 1.0
        return mutablePriceMap[itemId] ?: 0.0
    }

    fun findIdByName(rawName: String): String? {
        val clean = rawName.trim().lowercase()
        if (clean.isEmpty()) return null
        return mutableNameMap.entries.firstOrNull { it.value.trim().lowercase() == clean }?.key
    }

    fun updatePriceFromMarket(itemId: String, newUnitPrice: Double) {
        if (itemId == "100300" || newUnitPrice <= 0.0) return
        mutablePriceMap[itemId] = newUnitPrice
        if (!mutableNameMap.containsKey(itemId)) {
            mutableNameMap[itemId] = "Vật phẩm #$itemId"
        }
        refreshItemList()
        saveInternalPrices()
    }

        private fun fetchUrlText(urlStr: String): String {
    val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 12000
        readTimeout = 15000
        instanceFollowRedirects = true // Bật lại chuyển hướng cho GitHub CDN
        setRequestProperty("Accept", "application/json, text/plain, */*")
        setRequestProperty("User-Agent", "Mozilla/5.0 (Android 12; Mobile)")
    }
    val code = conn.responseCode
    if (code !in 200..299) {
        throw Exception("HTTP $code")
    }
    return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
}



    private fun extractPriceFromObject(obj: com.google.gson.JsonObject): Double {
        val keys = listOf("price", "price_fe", "fe", "unitPrice", "unit_price", "median", "avg", "value")
        for (k in keys) {
            val el = obj.get(k)
            if (el != null && el.isJsonPrimitive && el.asJsonPrimitive.isNumber) {
                val v = el.asDouble
                if (v > 0.0) return v
            }
        }
        return 0.0
    }

    private fun extractIdFromObject(obj: com.google.gson.JsonObject): String? {
        val keys = listOf("id", "item_id", "itemId", "base_id", "baseId", "cfgId")
        for (k in keys) {
            val el = obj.get(k)
            if (el != null && el.isJsonPrimitive) {
                val s = el.asString.trim()
                if (s.isNotEmpty() && s != "0") return s
            }
        }
        return null
    }

    private fun extractNameFromObject(obj: com.google.gson.JsonObject): String? {
        val keys = listOf("name_en", "name", "en", "title", "zhName")
        for (k in keys) {
            val el = obj.get(k)
            if (el != null && el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                val s = el.asString.trim()
                if (s.isNotEmpty()) return s
            }
        }
        return null
    }

    private fun parseElementRecursive(el: JsonElement): Int {
        var count = 0
        if (el.isJsonArray) {
            for (child in el.asJsonArray) {
                if (!child.isJsonObject) continue
                val item = child.asJsonObject
                val id = extractIdFromObject(item) ?: continue
                val p = extractPriceFromObject(item)
                if (p > 0.0) { mutablePriceMap[id] = p; count++ }
                extractNameFromObject(item)?.let { mutableNameMap[id] = it }
            }
        } else if (el.isJsonObject) {
            val obj = el.asJsonObject
            // Nếu bọc trong key "prices", "data", hoặc "items"
            for (wrapKey in listOf("prices", "data", "items", "result")) {
                if (obj.has(wrapKey) && (obj.get(wrapKey).isJsonObject || obj.get(wrapKey).isJsonArray)) {
                    count += parseElementRecursive(obj.get(wrapKey))
                }
            }
            // Nếu là Map dạng { "100300": 1.0 } hoặc { "100300": { "price": 1.0 } }
            for ((key, valEl) in obj.entrySet()) {
                if (!key.all { it.isDigit() }) continue
                if (valEl.isJsonPrimitive && valEl.asJsonPrimitive.isNumber) {
                    val p = valEl.asDouble
                    if (p > 0.0) { mutablePriceMap[key] = p; count++ }
                } else if (valEl.isJsonObject) {
                    val sub = valEl.asJsonObject
                    val p = extractPriceFromObject(sub)
                    if (p > 0.0) { mutablePriceMap[key] = p; count++ }
                    extractNameFromObject(sub)?.let { mutableNameMap[key] = it }
                }
            }
        }
        return count
    }

    private fun parseAndMergePriceJson(rawJson: String): Int {
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return 0
        return parseElementRecursive(JsonParser.parseString(trimmed))
    }
    suspend fun syncFromPCShare(): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        importFromDownloadFolder()
        val primaryUrl = getSavedPriceUrl()
        val errors = mutableListOf<String>()

        // 1. Tải danh sách tên vật phẩm từ TITrack (SS14)
        try {
            val nameJson = fetchUrlText(DEFAULT_NAME_URL)
            val root = JsonParser.parseString(nameJson.trim())
            if (root.isJsonObject) {
                val obj = root.asJsonObject
                if (obj.has("items") && obj.get("items").isJsonArray) {
                    for (el in obj.getAsJsonArray("items")) {
                        if (!el.isJsonObject) continue
                        val item = el.asJsonObject
                        val id = extractIdFromObject(item) ?: continue
                        val name = extractNameFromObject(item)
                        if (!name.isNullOrBlank()) mutableNameMap[id] = name
                    }
                } else {
                    for ((id, v) in obj.entrySet()) {
                        if (v.isJsonPrimitive && v.asJsonPrimitive.isString && v.asString.isNotBlank()) {
                            mutableNameMap[id] = v.asString
                        }
                    }
                }
            } else if (root.isJsonArray) {
                parseElementRecursive(root)
            }
        } catch (e: Exception) {
            errors.add("Tên đồ: ${e.message}")
        }

            suspend fun syncPricesFromNetwork(context: Context): String = withContext(Dispatchers.IO) {
        val baseUrl = "https://etor-beta.710421059.xyz/etor-api/api"
        try {
            // Bước 1: Lấy mã mùa thực tế từ season-status
            val statusJson = fetchUrlText("$baseUrl/player/season-status")
            val seasonId = extractSeasonId(statusJson)
                ?: return@withContext "⚠️ Không tìm thấy mã mùa trong: $statusJson"

            // Bước 2: Tải bảng giá theo đúng mã mùa
            val priceUrl = "$baseUrl/prices-snapshot/$seasonId"
            val priceJson = fetchUrlText(priceUrl)
            val parsed = parsePriceJson(priceJson)

            if (parsed.isNotEmpty()) {
                cachedPrices.putAll(parsed)
                saveLearnedPrices(context) // Lưu cache xuống Download để dùng offline
                return@withContext "✅ Đồng bộ thành công ${parsed.size} món (Mùa $seasonId)"
            } else {
                return@withContext "⚠️ Mùa $seasonId trả về dữ liệu trống"
            }
        } catch (e: Exception) {
            return@withContext "❌ Lỗi kết nối ETor: ${e.message}"
        }
    }

        private fun extractSeasonId(jsonText: String): String? {
        // Ưu tiên lấy chính xác trường "currentSeasonId" (ví dụ: "1601")
        val primaryRegex = Regex("""\"currentSeasonId\"\s*:\s*\"?(\d+)\"?""")
        primaryRegex.find(jsonText)?.groupValues?.get(1)?.let { return it }

        // Dự phòng nếu tên trường thay đổi
        val fallbackRegex = Regex("""\"(?:seasonId|season|id)\"\s*:\s*\"?(\d+)\"?""")
        return fallbackRegex.find(jsonText)?.groupValues?.get(1)
    }

        // 2. Thử lần lượt các nguồn giá của PC (TLI Companion API -> v1 -> GitHub)
        val candidateUrls = listOf(primaryUrl, ALT_COMPANION_URL, FALLBACK_GITHUB_URL).distinct()
        var updatedCount = 0

        for (url in candidateUrls) {
            try {
                val rawText = fetchUrlText(url)
                updatedCount = parseAndMergePriceJson(rawText)
                if (updatedCount > 0) {
                    lastSyncDebugInfo = "OK ($updatedCount món từ $url)"
                    break
                } else {
                    errors.add("$url -> JSON rỗng/lạ")
                }
            } catch (e: Exception) {
                errors.add("$url -> ${e.message}")
            }
        }

        if (updatedCount == 0) {
            lastSyncDebugInfo = "Lỗi: ${errors.joinToString(" | ")}"
        }

        mutablePriceMap["100300"] = 1.0
        mutableNameMap["100300"] = "Flame Elementium"
        refreshItemList()
        saveInternalPrices()
        Pair(updatedCount > 0, updatedCount)
    }

    fun importFromDownloadFolder(): Boolean {
        var imported = false
        try {
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val externalPriceFile = File(downloadDir, "TLI_Prices.json")
            val externalNameFile = File(downloadDir, "TLI_Items.json")
            val stringType = object : TypeToken<Map<String, String>>() {}.type

            if (externalNameFile.exists()) {
                gson.fromJson<Map<String, String>>(externalNameFile.readText(Charsets.UTF_8), stringType)?.let {
                    mutableNameMap.putAll(it); imported = true
                }
            }
            if (externalPriceFile.exists() && parseAndMergePriceJson(externalPriceFile.readText(Charsets.UTF_8)) > 0) {
                imported = true
            }
            if (imported) {
                mutablePriceMap["100300"] = 1.0
                refreshItemList()
                saveInternalPrices()
            }
        } catch (_: Exception) {}
        return imported
    }

    fun importFromUri(context: Context, uri: android.net.Uri): Int {
        var count = 0
        try {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: return 0
            val trimmed = raw.trim()
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                count += parseAndMergePriceJson(trimmed)
                val root = JsonParser.parseString(trimmed)
                if (root.isJsonObject) {
                    for ((id, v) in root.asJsonObject.entrySet()) {
                        if (v.isJsonPrimitive && v.asJsonPrimitive.isString) {
                            mutableNameMap[id] = v.asString; count++
                        }
                    }
                }
            } else {
                raw.lineSequence().forEach { line ->
                    val parts = line.split("=", limit = 2)
                    if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                        mutableNameMap[parts[0].trim()] = parts[1].trim(); count++
                    }
                }
            }
            if (count > 0) {
                mutablePriceMap["100300"] = 1.0
                refreshItemList()
                saveInternalPrices()
            }
        } catch (_: Exception) {}
        return count
    }

    private fun loadInternalPrices() {
        try {
            localPriceFile?.takeIf { it.exists() }?.let { f ->
                val dType = object : TypeToken<Map<String, Double>>() {}.type
                gson.fromJson<Map<String, Double>>(f.readText(Charsets.UTF_8), dType)?.let { mutablePriceMap.putAll(it) }
            }
            localNameFile?.takeIf { it.exists() }?.let { f ->
                val sType = object : TypeToken<Map<String, String>>() {}.type
                gson.fromJson<Map<String, String>>(f.readText(Charsets.UTF_8), sType)?.let { mutableNameMap.putAll(it) }
            }
        } catch (_: Exception) {}
    }

    private fun saveInternalPrices() {
        try {
            localPriceFile?.writeText(gson.toJson(mutablePriceMap), Charsets.UTF_8)
            localNameFile?.writeText(gson.toJson(mutableNameMap), Charsets.UTF_8)
            // Đồng thời xuất bản sao ra thư mục Download để bạn dễ kiểm tra hoặc chép sang PC
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(downloadDir, "TLI_Prices_Learned.json").writeText(gson.toJson(mutablePriceMap), Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    private fun refreshItemList() {
        val allIds = (mutableNameMap.keys + mutablePriceMap.keys).distinct()
        itemList = allIds.map { id ->
            ItemInfo(id, mutableNameMap[id] ?: "Vật phẩm #$id", mutablePriceMap[id] ?: 0.0)
        }
    }

    fun searchItems(query: String): List<ItemInfo> {
        if (query.isBlank()) return itemList.take(50)
        val q = query.trim().lowercase()
        return itemList.filter { it.name.lowercase().contains(q) || it.id.contains(q) }
    }
}
