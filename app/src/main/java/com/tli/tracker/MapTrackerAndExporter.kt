package com.tli.tracker

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

class MapTrackerAndExporter {
    companion object {
        const val FE_BASE_ID = "100300"
        const val TAX_MULTIPLIER = 0.875
    }

    private val itemAddOrUpdateRegex = Regex(
        """ItemChange@ (?:Add|Update) Id=(\d+)_[^\s]+ BagNum=(\d+) in PageId=(\d+) SlotId=(\d+)"""
    )
    private val itemDelRegex = Regex(
        """ItemChange@ Delete Id=(\d+)_[^\s]+ in PageId=(\d+) SlotId=(\d+)"""
    )
    private val protoStartRegex = Regex(
        """ItemChange@ ProtoName=(MoveWareHouseItems|Xchg\w*|Booth\w*|Mail\w*) start""",
        RegexOption.IGNORE_CASE
    )
    private val protoEndRegex = Regex(
        """ItemChange@ ProtoName=(MoveWareHouseItems|Xchg\w*|Booth\w*|Mail\w*) end""",
        RegexOption.IGNORE_CASE
    )
    private val portalSceneRegex = Regex(
        """FightUIVisibleMgr@SetFightUIVisible = true, VisibleReason = PortalLevelScene"""
    )

    private val searchSendRegex = Regex("""Socket SendMessage STT----XchgSearchPrice----SynId\s*=\s*(\d+)""")
    private val searchRecvRegex = Regex("""Socket RecvMessage STT----XchgSearchPrice----SynId\s*=\s*(\d+)""")
    private val socketEndRegex = Regex("""Socket (?:SendMessage|RecvMessage) End----""")
    private val referIdRegex = Regex("""\+refer\s*\[(\d+)\]""")
    private val unitPriceEntryRegex = Regex("""\+unitPrices\+\d+\s*\[(\d+(?:\.\d+)?)\]""")
    private val countEntryRegex = Regex("""\+(?:counts|nums|amounts)\+\d+\s*\[(\d+)\]""")

    private val pendingSearchSynIds = mutableMapOf<String, String>()
    private var currentSocketMode = ""
    private var currentSynId = ""
    private var isKey4Filter = false

    private val recvPriceList = mutableListOf<Double>()
    private val recvCountList = mutableListOf<Int>()

    private val slotState = mutableMapOf<String, Int>()
    private var isIgnoredProto = false

    private var currentMapCount = 1
    private var mapStartTime = System.currentTimeMillis()

    private val mapCostItems = mutableMapOf<String, Int>()
    private var rawFeDropped = 0
    private val lootedItems = mutableMapOf<String, Int>()

    fun processLogChunk(chunk: String) {
        chunk.lineSequence().forEach { line ->
            if (line.contains("LogRenderer")) return@forEach

            val sendMatch = searchSendRegex.find(line)
            if (sendMatch != null) {
                currentSocketMode = "SEND"
                currentSynId = sendMatch.groupValues[1]
                isKey4Filter = false
                return@forEach
            }

            val recvMatch = searchRecvRegex.find(line)
            if (recvMatch != null) {
                currentSocketMode = "RECV"
                currentSynId = recvMatch.groupValues[1]
                recvPriceList.clear()
                recvCountList.clear()
                return@forEach
            }

            if (socketEndRegex.containsMatchIn(line)) {
                if (currentSocketMode == "RECV" && currentSynId.isNotEmpty()) {
                    finalizeMarketPrice(currentSynId)
                }
                currentSocketMode = ""
                currentSynId = ""
                isKey4Filter = false
                return@forEach
            }

            if (currentSocketMode == "SEND" && currentSynId.isNotEmpty()) {
                if (line.contains("+key [4]")) {
                    isKey4Filter = true
                } else if (isKey4Filter) {
                    val refMatch = referIdRegex.find(line)
                    if (refMatch != null) {
                        val baseId = refMatch.groupValues[1]
                        if (baseId != "0") {
                            pendingSearchSynIds[currentSynId] = baseId
                        }
                        isKey4Filter = false
                    }
                }
            } else if (currentSocketMode == "RECV" && currentSynId.isNotEmpty()) {
                val pMatch = unitPriceEntryRegex.find(line)
                if (pMatch != null) {
                    pMatch.groupValues[1].toDoubleOrNull()?.let { recvPriceList.add(it) }
                }
                val cMatch = countEntryRegex.find(line)
                if (cMatch != null) {
                    cMatch.groupValues[1].toIntOrNull()?.let { recvCountList.add(it) }
                }
            }

            if (protoStartRegex.containsMatchIn(line)) {
                isIgnoredProto = true
                return@forEach
            }
            if (protoEndRegex.containsMatchIn(line)) {
                isIgnoredProto = false
                return@forEach
            }

            if (portalSceneRegex.containsMatchIn(line)) {
                if (rawFeDropped > 0 || lootedItems.isNotEmpty() || mapCostItems.isNotEmpty()) {
                    exportMapToTxt()
                    currentMapCount++
                    resetCurrentMapData()
                }
            }

            val addOrUpdateMatch = itemAddOrUpdateRegex.find(line)
            if (addOrUpdateMatch != null) {
                val baseId = addOrUpdateMatch.groupValues[1]
                val newBagNum = addOrUpdateMatch.groupValues[2].toIntOrNull() ?: 0
                val pageId = addOrUpdateMatch.groupValues[3]
                val slotId = addOrUpdateMatch.groupValues[4]

                val slotKey = "${pageId}_${slotId}"
                val isAddEvent = line.contains("ItemChange@ Add")
                val oldNum = slotState[slotKey]

                slotState[slotKey] = newBagNum

                if (pageId == "102" && !isIgnoredProto) {
                    if (oldNum == null && !isAddEvent) {
                        return@forEach
                    }
                    val baseline = oldNum ?: 0
                    val delta = newBagNum - baseline

                    if (delta > 0) {
                        if (baseId == FE_BASE_ID) {
                            rawFeDropped += delta
                        } else {
                            lootedItems[baseId] = (lootedItems[baseId] ?: 0) + delta
                        }
                    } else if (delta < 0) {
                        val spent = -delta
                        mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + spent
                    }
                }
            }

            val delMatch = itemDelRegex.find(line)
            if (delMatch != null) {
                val baseId = delMatch.groupValues[1]
                val pageId = delMatch.groupValues[2]
                val slotId = delMatch.groupValues[3]
                val slotKey = "${pageId}_${slotId}"
                val oldNum = slotState[slotKey] ?: 0

                if (pageId == "102" && !isIgnoredProto && oldNum > 0) {
                    mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + oldNum
                }
                slotState.remove(slotKey)
            }
        }
    }
    private fun finalizeMarketPrice(synId: String) {
        val targetBaseId = pendingSearchSynIds.remove(synId) ?: return
        if (recvPriceList.isEmpty()) return

        val volumeByPrice = mutableMapOf<Double, Int>()
        recvPriceList.forEachIndexed { index, price ->
            if (price > 0.0) {
                val qty = if (index < recvCountList.size) recvCountList[index] else 1
                volumeByPrice[price] = (volumeByPrice[price] ?: 0) + qty
            }
        }

        val bestEntry = volumeByPrice.entries.maxWithOrNull(
            compareBy<Map.Entry<Double, Int>> { it.value }.thenByDescending { it.key }
        )

        if (bestEntry != null && bestEntry.key > 0.0) {
            PriceRepository.updatePriceFromMarket(targetBaseId, bestEntry.key)
        }
    }

    private fun resetCurrentMapData() {
        mapStartTime = System.currentTimeMillis()
        mapCostItems.clear()
        rawFeDropped = 0
        lootedItems.clear()
    }

    fun exportMapToTxt() {
        if (rawFeDropped == 0 && lootedItems.isEmpty() && mapCostItems.isEmpty()) return

        val durationSec = (System.currentTimeMillis() - mapStartTime) / 1000
        val timeStamp = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date())

        var totalCostFe = 0.0
        val costDetails = StringBuilder()
        mapCostItems.forEach { (id, count) ->
            val name = PriceRepository.nameMap[id] ?: "Vật phẩm #$id"
            val cost = PriceRepository.getPrice(id) * count
            totalCostFe += cost
            costDetails.appendLine("  - $name (ID: $id) x$count : -${fmt(cost)} FE")
        }

        var totalItemsNetFe = 0.0
        val itemDetails = StringBuilder()
        lootedItems.forEach { (id, count) ->
            val name = PriceRepository.nameMap[id] ?: "Vật phẩm #$id"
            val rawVal = PriceRepository.getPrice(id) * count
            val netVal = rawVal * TAX_MULTIPLIER
            totalItemsNetFe += netVal
            itemDetails.appendLine("  + $name (ID: $id) x$count : ${fmt(netVal)} FE (Sau thuế)")
        }

        val netProfitFe = rawFeDropped + totalItemsNetFe - totalCostFe

        val sb = StringBuilder()
        sb.appendLine("==================================================")
        sb.appendLine("MAP #$currentMapCount | Lúc: $timeStamp | Thời gian: ${durationSec}s")
        sb.appendLine("--------------------------------------------------")
        sb.appendLine("1. CHI PHÍ BẢN ĐỒ (Khoản âm): -${fmt(totalCostFe)} FE")
        if (costDetails.isNotEmpty()) sb.append(costDetails)

        sb.appendLine("2. TỔNG FE NHẶT TRỰC TIẾP: +${fmt(rawFeDropped.toDouble())} FE")

        sb.appendLine("3. TỔNG GIÁ TRỊ VẬT PHẨM THU ĐƯỢC (Trừ 12.5% thuế): +${fmt(totalItemsNetFe)} FE")
        if (itemDetails.isNotEmpty()) sb.append(itemDetails)

        sb.appendLine("--------------------------------------------------")
        sb.appendLine("=> LỢI NHUẬN RÒNG MAP #$currentMapCount: ${fmt(netProfitFe)} FE")
        sb.appendLine("==================================================\n")

        val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val outFile = File(downloadDir, "TLI_Farm_Log.txt")
        outFile.appendText(sb.toString(), Charsets.UTF_8)
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)
}
