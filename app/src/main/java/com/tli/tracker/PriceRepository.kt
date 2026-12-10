package com.tli.tracker

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL

data class ItemInfo(val id: String, val name: String, val priceFe: Double)

object PriceRepository {
    private var itemList: List<ItemInfo> = emptyList()
    private val mutablePriceMap = mutableMapOf<String, Double>()
    var nameMap: Map<String, String> = emptyMap()
        private set

    private var localPriceFile: File? = null
    private val gson = Gson()

    fun init(context: Context) {
        localPriceFile = File(context.filesDir, "custom_prices.json")
        loadLocalPrices()
    }

    fun getPrice(itemId: String): Double {
        if (itemId == "100300") return 1.0
        return mutablePriceMap[itemId] ?: 0.0
    }

    fun updatePriceFromMarket(itemId: String, newUnitPrice: Double) {
        if (itemId == "100300" || newUnitPrice <= 0.0) return
        mutablePriceMap[itemId] = newUnitPrice
        refreshItemList()
        saveLocalPrices()
    }

    private fun loadLocalPrices() {
        try {
            val file = localPriceFile ?: return
            if (file.exists()) {
                val type = object : TypeToken<Map<String, Double>>() {}.type
                val saved: Map<String, Double>? = gson.fromJson(file.readText(), type)
                if (saved != null) mutablePriceMap.putAll(saved)
            }
        } catch (_: Exception) {}
    }

    private fun saveLocalPrices() {
        try {
            localPriceFile?.writeText(gson.toJson(mutablePriceMap))
        } catch (_: Exception) {}
    }

    suspend fun syncFromCommunity(
        priceUrl: String = "https://githubusercontent.com",
        nameUrl: String = "https://githubusercontent.com"
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val priceJson = URL(priceUrl).readText()
            val nameJson = URL(nameUrl).readText()

            val doubleType = object : TypeToken<Map<String, Double>>() {}.type
            val stringType = object : TypeToken<Map<String, String>>() {}.type

            val remotePrices: Map<String, Double> = gson.fromJson(priceJson, doubleType) ?: emptyMap()
            nameMap = gson.fromJson(nameJson, stringType) ?: emptyMap()

            remotePrices.forEach { (id, price) ->
                if (!mutablePriceMap.containsKey(id)) {
                    mutablePriceMap[id] = price
                }
            }
            mutablePriceMap["100300"] = 1.0
            refreshItemList()
            saveLocalPrices()
            true
        } catch (e: Exception) {
            mutablePriceMap["100300"] = 1.0
            refreshItemList()
            false
        }
    }

    private fun refreshItemList() {
        itemList = nameMap.map { (id, name) ->
            ItemInfo(id, name, mutablePriceMap[id] ?: 0.0)
        }
    }

    fun searchItems(query: String): List<ItemInfo> {
        if (query.isBlank()) return itemList.take(50)
        val q = query.trim().lowercase()
        return itemList.filter {
            it.name.lowercase().contains(q) || it.id.contains(q)
        }
    }
}
