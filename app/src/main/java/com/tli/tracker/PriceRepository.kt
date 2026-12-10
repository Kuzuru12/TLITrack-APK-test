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

    val DEFAULT_PRICE_URL = "https://tlicompanion.com"
    val FALLBACK_PRICE_URL = "https://githubusercontent.com"
    val ETOR_BACKUP_URL = "https://981001.xyz"
    val DEFAULT_NAME_URL = "https://githubusercontent.com"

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
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "TLICompanion-Android/1.0")
            setRequestProperty("Accept", "application/json")
        }
        if (conn.responseCode !in 200..299) throw Exception("HTTP ${conn.responseCode}")
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun parseAndMergePriceJson(rawJson: String): Int {
        var count = 0
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return 0

        val rootElement = JsonParser.parseString(trimmed)
        if (!rootElement.isJsonObject) return 0

        val obj = rootElement.asJsonObject
        val targetObj = if (obj.has("prices") && obj.get("prices").isJsonObject) {
            obj.getAsJsonObject("prices")
        } else obj

        if (targetObj.has("data") && targetObj.get("data").isJsonArray) {
            for (el in targetObj.getAsJsonArray("data")) {
                if (!el.isJsonObject) continue
                val item = el.asJsonObject
                val id = item.get("id")?.asString ?: continue
                val p = item.get("price")?.asDouble ?: item.get("fe")?.asDouble ?: 0.0
                if (p > 0.0) { mutablePriceMap[id] = p; count++ }
                val n = item.get("name")?.asString ?: item.get("name_en")?.asString
                if (!n.isNullOrBlank()) mutableNameMap[id] = n
            }
        }

        for ((id, valueEl) in targetObj.entrySet()) {
            if (id == "data" || id == "updatedAt" || id == "season") continue
            if (valueEl.isJsonPrimitive && valueEl.asJsonPrimitive.isNumber) {
                val p = valueEl.asDouble
                if (p > 0.0) { mutablePriceMap[id] = p; count++ }
            } else if (valueEl.isJsonObject) {
                val sub = valueEl.asJsonObject
                val p = sub.get("price")?.asDouble ?: sub.get("fe")?.asDouble ?: sub.get("unitPrice")?.asDouble ?: 0.0
                if (p > 0.0) { mutablePriceMap[id] = p; count++ }
                val n = sub.get("name")?.asString ?: sub.get("name_en")?.asString ?: sub.get("zhName")?.asString
                if (!n.isNullOrBlank()) mutableNameMap[id] = n
            }
        }
        return count
    }
    suspend fun syncFromPCShare(): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        importFromDownloadFolder()
        val primaryUrl = getSavedPriceUrl()
        val savedNameUrl = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.getString(KEY_NAME_URL, DEFAULT_NAME_URL) ?: DEFAULT_NAME_URL
        val nameUrl = if (savedNameUrl == "https://githubusercontent.com") DEFAULT_NAME_URL else savedNameUrl

        try {
            val nameJson = fetchUrlText(nameUrl)
            val root = JsonParser.parseString(nameJson.trim())
            if (root.isJsonObject) {
                val obj = root.asJsonObject
                if (obj.has("items") && obj.get("items").isJsonArray) {
                    for (el in obj.getAsJsonArray("items")) {
                        if (!el.isJsonObject) continue
                        val item = el.asJsonObject
                        val id = item.get("id")?.asString ?: continue
                        val name = item.get("name_en")?.asString ?: item.get("name")?.asString
                        if (!name.isNullOrBlank()) mutableNameMap[id] = name
                    }
                } else {
                    for ((id, v) in obj.entrySet()) {
                        if (v.isJsonPrimitive && v.asJsonPrimitive.isString && v.asString.isNotBlank()) {
                            mutableNameMap[id] = v.asString
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        val candidateUrls = listOf(primaryUrl, FALLBACK_PRICE_URL, ETOR_BACKUP_URL).distinct()
        var updatedCount = 0
        for (url in candidateUrls) {
            try {
                val rawText = fetchUrlText(url)
                updatedCount = parseAndMergePriceJson(rawText)
                if (updatedCount > 0) break
            } catch (_: Exception) {}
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
                    val obj = root.asJsonObject
                    if (obj.has("items") && obj.get("items").isJsonArray) {
                        for (el in obj.getAsJsonArray("items")) {
                            if (!el.isJsonObject) continue
                            val item = el.asJsonObject
                            val id = item.get("id")?.asString ?: continue
                            val name = item.get("name_en")?.asString ?: item.get("name")?.asString
                            if (!name.isNullOrBlank()) { mutableNameMap[id] = name; count++ }
                        }
                    } else {
                        for ((id, v) in obj.entrySet()) {
                            if (v.isJsonPrimitive && v.asJsonPrimitive.isString) {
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
