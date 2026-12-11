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

enum class GameMode(val label: String, val seasonSuffix: String) {
    NORMAL("Normal", "01"),
    HARDCORE("Hardcore", "31"),
    SSF("SSF (Tự cung)", "ssf")
}

object PriceRepository {
    private const val PREFS_NAME = "tli_price_prefs"
    private const val KEY_PRICE_URL = "pc_price_url"
    private const val KEY_GAME_MODE = "selected_game_mode"

    private const val ETOR_BASE_API = "https://etor-beta." + "710421059.xyz" + "/etor-api/api"
    val DEFAULT_PRICE_URL = ETOR_BASE_API + "/prices-snapshot/1601"
    val DEFAULT_NAME_URL = "https://raw.github" + "usercontent.com" + "/Apheliops/TLI-Blessing/main/items.json"

    private var itemList: List<ItemInfo> = emptyList()
    private val mutablePriceMap = mutableMapOf<String, Double>()
    private val mutableNameMap = mutableMapOf<String, String>()
    val nameMap: Map<String, String> get() = mutableNameMap

    var lastSyncDebugInfo: String = "Chưa đồng bộ"
        private set

    private var localNameFile: File? = null
    private var appContext: Context? = null
    private val gson = Gson()

    fun init(context: Context) {
        appContext = context.applicationContext
        localNameFile = File(context.filesDir, "custom_names.json")
        loadBundledAssetNames(context)
        loadInternalData()
        importFromDownloadFolder()
        refreshItemList()
    }

    fun getGameMode(): GameMode {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs?.getString(KEY_GAME_MODE, GameMode.NORMAL.name) ?: GameMode.NORMAL.name
        return try { GameMode.valueOf(saved) } catch (_: Exception) { GameMode.NORMAL }
    }

    fun setGameMode(mode: GameMode) {
        val prefs = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs?.edit()?.putString(KEY_GAME_MODE, mode.name)?.apply()
        mutablePriceMap.clear()
        loadInternalData()
        refreshItemList()
    }

    private fun getPriceFileForCurrentMode(): File? {
        val dir = appContext?.filesDir ?: return null
        return File(dir, "custom_prices_${getGameMode().name.lowercase()}.json")
    }

    private fun loadBundledAssetNames(context: Context) {
        try {
            val raw = context.assets.open("items.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseNameJsonText(raw)
        } catch (_: Exception) {}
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
    private fun cleanBomAndTrim(raw: String): String {
        return raw.removePrefix("\uFEFF").trim()
    }

    private fun fetchUrlText(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12000
            readTimeout = 15000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("User-Agent", "Mozilla/5.0 (Android 12; Mobile)")
        }
        val code = conn.responseCode
        if (code !in 200..299) {
            throw Exception("HTTP $code")
        }
        return cleanBomAndTrim(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    private fun extractSeasonPrefix(jsonText: String): String {
        val primaryRegex = Regex("""\"currentSeasonId\"\s*:\s*\"?(\d+)\"?""")
        val fullId = primaryRegex.find(jsonText)?.groupValues?.getOrNull(1) ?: "1601"
        return if (fullId.length >= 2) fullId.dropLast(2) else "16"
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

    private fun parseNameJsonText(rawText: String): Int {
        var added = 0
        val cleaned = cleanBomAndTrim(rawText)
        if (!cleaned.startsWith("{") && !cleaned.startsWith("[")) return 0
        val root = JsonParser.parseString(cleaned)
        if (root.isJsonObject) {
            val obj = root.asJsonObject
            if (obj.has("items") && obj.get("items").isJsonArray) {
                for (el in obj.getAsJsonArray("items")) {
                    if (!el.isJsonObject) continue
                    val item = el.asJsonObject
                    val id = extractIdFromObject(item) ?: continue
                    val name = extractNameFromObject(item)
                    if (!name.isNullOrBlank()) { mutableNameMap[id] = name; added++ }
                }
            } else {
                for ((id, v) in obj.entrySet()) {
                    if (v.isJsonPrimitive && v.asJsonPrimitive.isString && v.asString.isNotBlank()) {
                        mutableNameMap[id] = v.asString; added++
                    }
                }
            }
        } else if (root.isJsonArray) {
            added += parseElementRecursive(root)
        }
        return added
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
            for (wrapKey in listOf("prices", "data", "items", "result")) {
                if (obj.has(wrapKey) && (obj.get(wrapKey).isJsonObject || obj.get(wrapKey).isJsonArray)) {
                    count += parseElementRecursive(obj.get(wrapKey))
                }
            }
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
        val trimmed = cleanBomAndTrim(rawJson)
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return 0
        return parseElementRecursive(JsonParser.parseString(trimmed))
    }
    suspend fun syncFromPCShare(): Pair<Boolean, Int> = withContext(Dispatchers.IO) {
        importFromDownloadFolder()
        val mode = getGameMode()
        val errors = mutableListOf<String>()

        // 1. Tải danh sách tên vật phẩm từ GitHub
        try {
            val nameJson = fetchUrlText(DEFAULT_NAME_URL)
            parseNameJsonText(nameJson)
        } catch (e: Exception) {
            errors.add("Tên đồ: ${e.message}")
        }

        if (mode == GameMode.SSF) {
            lastSyncDebugInfo = "Chế độ SSF: Dùng giá nội bộ (${mutablePriceMap.size} món)"
            mutablePriceMap["100300"] = 1.0
            mutableNameMap["100300"] = "Flame Elementium"
            refreshItemList()
            saveInternalPrices()
            return@withContext Pair(true, mutablePriceMap.size)
        }

        // 2. Đồng bộ giá ETor theo chế độ Normal (01) hoặc Hardcore (31)
        var updatedCount = 0
        try {
            val statusJson = fetchUrlText("$ETOR_BASE_API/player/season-status")
            val prefix = extractSeasonPrefix(statusJson)
            val targetSeasonId = "$prefix${mode.seasonSuffix}"
            val dynamicEtorUrl = "$ETOR_BASE_API/prices-snapshot/$targetSeasonId"

            val candidateUrls = listOf(dynamicEtorUrl, getSavedPriceUrl()).distinct()
            for (url in candidateUrls) {
                try {
                    val rawText = fetchUrlText(url)
                    updatedCount = parseAndMergePriceJson(rawText)
                    if (updatedCount > 0) {
                        lastSyncDebugInfo = "OK [${mode.label} - Mùa $targetSeasonId]: $updatedCount món"
                        break
                    } else {
                        errors.add("$url -> JSON trống")
                    }
                } catch (e: Exception) {
                    errors.add("$url -> ${e.message}")
                }
            }
        } catch (e: Exception) {
            errors.add("SeasonStatus -> ${e.message}")
        }

        if (updatedCount == 0) {
            lastSyncDebugInfo = "Lỗi [${mode.label}]: ${errors.joinToString(" | ")}"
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

            if (externalNameFile.exists() && parseNameJsonText(externalNameFile.readText(Charsets.UTF_8)) > 0) {
                imported = true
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
            val trimmed = cleanBomAndTrim(raw)
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                count += parseAndMergePriceJson(trimmed)
                count += parseNameJsonText(trimmed)
            } else {
                trimmed.lineSequence().forEach { line ->
                    val cleanLine = cleanBomAndTrim(line)
                    val parts = cleanLine.split("=", limit = 2)
                    if (parts.size == 2) {
                        val k = parts.first().trim()
                        val v = parts.last().trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) {
                            mutableNameMap[k] = v
                            count++
                        }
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

    private fun loadInternalData() {
        try {
            getPriceFileForCurrentMode()?.takeIf { it.exists() }?.let { f ->
                val dType = object : TypeToken<Map<String, Double>>() {}.type
                gson.fromJson<Map<String, Double>>(cleanBomAndTrim(f.readText(Charsets.UTF_8)), dType)?.let { mutablePriceMap.putAll(it) }
            }
            localNameFile?.takeIf { it.exists() }?.let { f ->
                val sType = object : TypeToken<Map<String, String>>() {}.type
                gson.fromJson<Map<String, String>>(cleanBomAndTrim(f.readText(Charsets.UTF_8)), sType)?.let { mutableNameMap.putAll(it) }
            }
        } catch (_: Exception) {}
    }

    private fun saveInternalPrices() {
        try {
            val mode = getGameMode()
            getPriceFileForCurrentMode()?.writeText(gson.toJson(mutablePriceMap), Charsets.UTF_8)
            localNameFile?.writeText(gson.toJson(mutableNameMap), Charsets.UTF_8)
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            File(downloadDir, "TLI_Prices_${mode.name}.json").writeText(gson.toJson(mutablePriceMap), Charsets.UTF_8)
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
