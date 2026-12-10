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

    // API trực tiếp của ETor (tự động thay thế {season} nếu có) và từ điển tên tiếng Anh từ TITrack
    const val DEFAULT_PRICE_URL = "https://981001.xyz{season}"
    const val FALLBACK_PRICE_URL = "https://710421059.xyz{season}"
    const val SEASON_STATUS_URL = "https://981001.xyz"
    const val DEFAULT_NAME_URL = "https://githubusercontent.com"

    private var itemList: List<ItemInfo> = emptyList()
    private val mutablePriceMap = mutableMapOf<String, Double>()
    private val mutableNameMap = mutableMapOf<String, String>()
    val nameMap: Map<String, String> get() = mutableNameMap

    private var localPriceFile: File? = null
    private var appContext: Context? = null
    private val gson = Gson()

    fun init(context: Context) {
        appContext = context.applicationContext
        localPriceFile = File(context.filesDir, "custom_prices.json")
        loadInternalPrices()
        importFromDownloadFolder()
    }

    fun getSavedPriceUrl(): String {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs?.getString(KEY_PRICE_URL, DEFAULT_PRICE_URL) ?: DEFAULT_PRICE_URL
        if (saved.contains("githubusercontent.com") && !saved.contains("https://githubusercontent.com")) {
            return DEFAULT_PRICE_URL
        }
        return saved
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

    // Tự động lấy mã mùa giải hiện tại từ ETor (mặc định fallback về "14")
    private fun resolveSeasonCode(): String {
        return try {
            val statusJson = fetchUrlText(SEASON_STATUS_URL)
            val root = JsonParser.parseString(statusJson)
            if (root.isJsonObject) {
                val obj = root.asJsonObject
                val dataObj = if (obj.has("data") && obj.get("data").isJsonObject) obj.getAsJsonObject("data") else obj
                dataObj.get("season")?.asString
                    ?: dataObj.get("seasonId")?.asString
                    ?: dataObj.get("currentSeason")?.asString
                    ?: "14"
            } else {
                "14"
            }
        } catch (_: Exception) {
            "14"
        }
    }

    private fun parseAndApplyPrices(priceRawText: String): Int {
        var updatedCount = 0
        val rootElement = JsonParser.parseString(priceRawText)

        if (rootElement.isJsonObject) {
            val obj = rootElement.asJsonObject

            // 1. Hỗ trợ định dạng API ETor: {"data": [{"id": "350513", "price": 910.8}, ...]}
            if (obj.has("data") && obj.get("data").isJsonArray) {
                val dataArray = obj.getAsJsonArray("data")
                for (el in dataArray) {
                    if (el.isJsonObject) {
                        val itemObj = el.asJsonObject
                        val id = itemObj.get("id")?.asString
                            ?: itemObj.get("baseId")?.asString
                            ?: continue
                        val p = itemObj.get("price")?.asDouble
                            ?: itemObj.get("fe")?.asDouble
                            ?: 0.0
                        if (p > 0.0) {
                            mutablePriceMap[id] = p
                            updatedCount++
                        }
                        val n = itemObj.get("name")?.asString ?: itemObj.get("zhName")?.asString
                        if (!n.isNullOrBlank()) {
                            mutableNameMap[id] = n
                        }
                    }
                }
            }

            // 2. Hỗ trợ định dạng đối tượng trực tiếp: {"ID": 10.5} hoặc {"ID": {"price": 10.5, "name": "..."}}
            for ((id, valueEl) in obj.entrySet()) {
                if (id == "data" || id == "code" || id == "msg" || id == "message") continue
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
        } else if (rootElement.isJsonArray) {
            // 3. Hỗ trợ định dạng mảng gốc: [{"id": "...", "price": ...}]
            for (el in rootElement.asJsonArray) {
                if (el.isJsonObject) {
                    val itemObj = el.asJsonObject
                    val id = itemObj.get("id")?.asString ?: continue
                    val p = itemObj.get("price")?.asDouble ?: 0.0
                    if (p > 0.0) {
                        mutablePriceMap[id] = p
                        updatedCount++
                    }
                }
            }
        }
        return updatedCount
    }

    // Tự động tải và phân tích đa định dạng JSON từ bản chia sẻ PC
    suspend fun syncFromPCShare(): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        importFromDownloadFolder()
        var priceUrl = getSavedPriceUrl()
        val nameUrl = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_NAME_URL, DEFAULT_NAME_URL) ?: DEFAULT_NAME_URL

        if (priceUrl.contains("{season}")) {
            val season = resolveSeasonCode()
            priceUrl = priceUrl.replace("{season}", season)
        }

        var updatedCount = 0
        try {
            // 1. Tải danh sách tên vật phẩm (hỗ trợ cả dạng {"ID": "Tên"} lẫn mảng đối tượng)
            try {
                val nameJson = fetchUrlText(nameUrl)
                val nameRoot = JsonParser.parseString(nameJson)
                if (nameRoot.isJsonObject) {
                    for ((id, el) in nameRoot.asJsonObject.entrySet()) {
                        if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                            val n = el.asString
                            if (n.isNotBlank()) mutableNameMap[id] = n
                        } else if (el.isJsonObject) {
                            val n = el.asJsonObject.get("name")?.asString
                            if (!n.isNullOrBlank()) mutableNameMap[id] = n
                        }
                    }
                } else if (nameRoot.isJsonArray) {
                    for (el in nameRoot.asJsonArray) {
                        if (el.isJsonObject) {
                            val itemObj = el.asJsonObject
                            val id = itemObj.get("id")?.asString ?: itemObj.get("baseId")?.asString
                            val n = itemObj.get("name")?.asString ?: itemObj.get("enName")?.asString
                            if (!id.isNullOrBlank() && !n.isNullOrBlank()) {
                                mutableNameMap[id] = n
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            // 2. Tải bảng giá từ máy chủ chính (tự chuyển sang máy chủ dự phòng nếu lỗi)
            val priceRawText = try {
                fetchUrlText(priceUrl)
            } catch (_: Exception) {
                val season = resolveSeasonCode()
                fetchUrlText(FALLBACK_PRICE_URL.replace("{season}", season))
            }

            updatedCount = parseAndApplyPrices(priceRawText)

            mutablePriceMap["100300"] = 1.0
            mutableNameMap["100300"] = "Flame Elementium"
            refreshItemList()
            saveInternalPrices()
            Pair(updatedCount > 0, updatedCount)
        } catch (e: Exception) {mutablePriceMap["100300"] = 1.0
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
val stringType = object : TypeToken<Map<String, String>>() {}.type
if (externalNameFile.exists()) {
gson.fromJson<Map<String, String>>(externalNameFile.readText(Charsets.UTF_8), stringType)?.let {
mutableNameMap.putAll(it)
imported = true
}
}
if (externalPriceFile.exists()) {
val count = parseAndApplyPrices(externalPriceFile.readText(Charsets.UTF_8))
if (count > 0) imported = true
}
if (imported) {
mutablePriceMap["100300"] = 1.0
refreshItemList()
saveInternalPrices()
}
} catch (_: Exception) {}
return imported
}
private fun loadInternalPrices() {
try {
val file = localPriceFile ?: return
if (file.exists()) {
val type = object : TypeToken<Map<String, Double>>() {}.type
gson.fromJson<Map<String, Double>>(file.readText(), type)?.let {
mutablePriceMap.putAll(it)
}
}
} catch (_: Exception) {}
}
private fun saveInternalPrices() {
try {
localPriceFile?.writeText(gson.toJson(mutablePriceMap))
} catch (_: Exception) {}
}
private fun refreshItemList() {
val allIds = (mutableNameMap.keys + mutablePriceMap.keys).distinct()
itemList = allIds.map { id ->
ItemInfo(id, mutableNameMap[id] ?: "Vật phẩm #$id", mutablePriceMap[id] ?: 0.0)
}
}
fun searchItems(query: String): List {
if (query.isBlank()) return itemList.take(50)
val q = query.trim().lowercase()
return itemList.filter { it.name.lowercase().contains(q) || it.id.contains(q) }
}
}
