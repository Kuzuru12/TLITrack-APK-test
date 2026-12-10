package com.tli.tracker

import android.content.Context
import android.os.Environment
import com.google.gson.Gson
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

    // Đường dẫn mặc định (tách chuỗi để không bị lỗi định dạng khi copy)
    val DEFAULT_PRICE_URL = "https://etor-zero." + "981001.xyz/etor-api/api/prices-snapshot/14"
    val FALLBACK_PRICE_URL = "https://etor-beta." + "710421059.xyz/etor-api/api/prices-snapshot/14"

        // Đường dẫn mặc định (tách chuỗi để không bị lỗi định dạng khi copy)
    val DEFAULT_PRICE_URL = "https://githubusercontent.com" + "julien-szy/tli-companion/main/data/prices.json"
    val FALLBACK_PRICE_URL = "https://etor-zero." + "981001.xyz/etor-api/api/prices-snapshot/14"
    val DEFAULT_NAME_URL = "https://githubusercontent.com" + "astockman99/TITrack/main/tlidb_items_seed_en.json"
    
    private var itemList: List<ItemInfo> = emptyList()
    private val mutablePriceMap = mutableMapOf<String, Double>()
    private val mutableNameMap = mutableMapOf<String, String>()
    val nameMap: Map<String, String> get() = mutableNameMap
    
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
        return prefs?.getString(KEY_PRICE_URL, DEFAULT_PRICE_URL) ?: DEFAULT_PRICE_URL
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
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    // Tự động tải và phân tích đa định dạng JSON từ bản chia sẻ PC
    suspend fun syncFromPCShare(): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        importFromDownloadFolder()
        val priceUrl = getSavedPriceUrl()
        val nameUrl = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_NAME_URL, DEFAULT_NAME_URL) ?: DEFAULT_NAME_URL

        var updatedCount = 0
        try {
            // 1. Tải danh sách tên vật phẩm (nếu có)
            try {
                val nameJson = fetchUrlText(nameUrl)
                val stringType = object : TypeToken<Map<String, String>>() {}.type
                val remoteNames: Map<String, String>? = gson.fromJson(nameJson, stringType)
                remoteNames?.forEach { (id, name) ->
                    if (name.isNotBlank()) mutableNameMap[id] = name
                }
            } catch (_: Exception) {}

            // 2. Tải bảng giá từ PC (hỗ trợ cả dạng {"ID": 10.5} lẫn dạng {"ID": {"price": 10.5, "name": "..."}})
            val priceRawText = fetchUrlText(priceUrl)
            val rootElement = JsonParser.parseString(priceRawText)

            if (rootElement.isJsonObject) {
                val obj = rootElement.asJsonObject
                                // Đọc mảng "data" từ API của ETor PC
                if (obj.has("data") && obj.get("data").isJsonArray) {
                    for (el in obj.getAsJsonArray("data")) {
                        val item = el.asJsonObject
                        val id = item.get("id")?.asString ?: continue
                        val p = item.get("price")?.asDouble ?: 0.0
                        if (p > 0.0) {
                            mutablePriceMap[id] = p
                            updatedCount++
                        }
                    }
                }
                
                for ((id, valueEl) in obj.entrySet()) {
                    if (valueEl.isJsonPrimitive && valueEl.asJsonPrimitive.isNumber) {
                        val p = valueEl.asDouble
                        if (p > 0.0) {
                            mutablePriceMap[id] = p
                            updatedCount++
                        }
                    } else if (valueEl.isJsonObject) {
                        val sub = valueEl.asJsonObject
                        val p = sub.get("price")?.asDouble
                            ?: sub.get("fe")?.asDouble
                            ?: sub.get("unitPrice")?.asDouble
                            ?: 0.0
                        if (p > 0.0) {
                            mutablePriceMap[id] = p
                            updatedCount++
                        }
                        val n = sub.get("name")?.asString ?: sub.get("zhName")?.asString
                        if (!n.isNullOrBlank()) {
                            mutableNameMap[id] = n
                        }
                    }
                }
            }

            mutablePriceMap["100300"] = 1.0
            mutableNameMap["100300"] = "Flame Elementium"
            refreshItemList()
            saveInternalPrices()
            Pair(updatedCount > 0, updatedCount)
        } catch (e: Exception) {
            mutablePriceMap["100300"] = 1.0
            if (!mutableNameMap.containsKey("100300")) {
                mutableNameMap["100300"] = "Flame Elementium"
            }
            refreshItemList()
            Pair(false, 0)
        }
    }

    fun importFromDownloadFolder(): Boolean {
        var imported = false
        try {
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val externalPriceFile = File(downloadDir, "TLI_Prices.json")
            val externalNameFile = File(downloadDir, "TLI_Items.json")
            val doubleType = object : TypeToken<Map<String, Double>>() {}.type
            val stringType = object : TypeToken<Map<String, String>>() {}.type

            if (externalNameFile.exists()) {
                gson.fromJson<Map<String, String>>(externalNameFile.readText(Charsets.UTF_8), stringType)?.let {
                    mutableNameMap.putAll(it)
                    imported = true
                }
            }
            if (externalPriceFile.exists()) {
                gson.fromJson<Map<String, Double>>(externalPriceFile.readText(Charsets.UTF_8), doubleType)?.let {
                    mutablePriceMap.putAll(it)
                    imported = true
                }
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
                val root = JsonParser.parseString(trimmed)
                if (root.isJsonObject) {
                    val obj = root.asJsonObject
                    if (obj.has("items") && obj.get("items").isJsonArray) {
                        for (el in obj.getAsJsonArray("items")) {
                            val item = el.asJsonObject
                            val id = item.get("id")?.asString ?: continue
                            val name = item.get("name_en")?.asString ?: item.get("name")?.asString
                            if (!name.isNullOrBlank()) { mutableNameMap[id] = name; count++ }
                        }
                    } else {
                        for ((id, v) in obj.entrySet()) {
                            if (v.isJsonPrimitive && v.asJsonPrimitive.isNumber && v.asDouble > 0) {
                                mutablePriceMap[id] = v.asDouble; count++
                            } else if (v.isJsonPrimitive && v.asJsonPrimitive.isString) {
                                mutableNameMap[id] = v.asString; count++
                            }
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
