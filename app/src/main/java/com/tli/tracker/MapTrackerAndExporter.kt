package com.tli.tracker

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

data class MapSummary(
    val mapNumber: Int,
    val costFe: Double,
    val rawFe: Int,
    val itemsNetFe: Double,
    val netProfitFe: Double,
    val durationSec: Long,
    val isFinished: Boolean
)

class MapTrackerAndExporter(private val onStatsUpdated: (String) -> Unit) {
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
    private val exitCombatRegex = Regex(
        """FightUIVisibleMgr@SetFightUIVisible = false"""
    )
    private val hideoutSceneRegex = Regex(
        """(?:LevelName|MapName|OpenLevel|SceneName).*?(?:Hideout|Town|MainCity|SafeZone|Hub|EmberRest)""",
        RegexOption.IGNORE_CASE
    )

    private var isInCombatMap = false

    private val searchSendRegex = Regex("""Socket SendMessage STT----XchgSearchPrice----SynId\s*=\s*(\d+)""")
    private val searchRecvRegex = Regex("""Socket RecvMessage STT----XchgSearchPrice----SynId\s*=\s*(\d+)""")
    private val socketEndRegex = Regex("""Socket (?:SendMessage|RecvMessage) End----""")
    private val referIdRegex = Regex("""\+(?:refer|itemId|baseId|cfgId)(?:\+\d+)?\s*\[(\d+)\]""")
    private val referNameRegex = Regex("""\+name(?:\+\d+)?\s*\[([^\]]+)\]""")
    private val unitPriceEntryRegex = Regex("""\+unitPrices\+\d+\s*\[(\d+(?:\.\d+)?)\]""")
    private val countEntryRegex = Regex("""\+(?:counts|nums|amounts)\+\d+\s*\[(\d+)\]""")

    private val pendingSearchSynIds = mutableMapOf<String, String>()
    private var currentSocketMode = ""
    private var currentSynId = ""
    private var lastLearnedPriceNote = ""

    private val feSlotAmounts = mutableMapOf<String, Int>()
    private val recvPriceList = mutableListOf<Double>()
    private val recvCountList = mutableListOf<Int>()

    private val slotState = mutableMapOf<String, Int>()
    private var isIgnoredProto = false

    private var currentMapCount = 1
    private var mapStartTime = System.currentTimeMillis()

    private val mapCostItems = mutableMapOf<String, Int>()
    private var rawFeDropped = 0
    private val lootedItems = mutableMapOf<String, Int>()

    private val completedMapsHistory = ArrayDeque<MapSummary>()
    private var sessionTotalProfitFe = 0.0
    private var sessionTotalMapSec = 0L
    private var sessionCompletedMaps = 0

    private val mapSpecialEventRegex = Regex(
        """(?:Affix|Modifier|LevelEvent|MonsterSpawn|Treasure|Goblin|Wandering|Mechanic)[^\r\n]*""",
        RegexOption.IGNORE_CASE
    )
    private val specialKeywordLabels = listOf(
        "Treasure" to "💰 Quái Kho Báu",
        "Goblin" to "💰 Quái Kho Báu",
        "Wandering" to "👻 Quái Lang Thang",
        "Divine" to "✨ Sự Kiện Thần Linh",
        "Tartarus" to "🌀 Sự Kiện Tartarus",
        "Boss" to "👑 Tăng Rơi Boss"
    )
    private val currentMapSpecials = mutableSetOf<String>()

    fun getOverlayDisplayText(): String {
        val sb = StringBuilder()

        val bagFeTotal = feSlotAmounts.values.sum()
        val bagStatus = if (feSlotAmounts.isNotEmpty()) "$bagFeTotal FE" else "Chưa nhận log"

        val liveSummary = buildCurrentSummary(isFinished = false)
        val totalProfitNow = sessionTotalProfitFe + liveSummary.netProfitFe
        val totalSecNow = sessionTotalMapSec + liveSummary.durationSec
        val fePerHour = if (totalSecNow > 5) (totalProfitNow * 3600.0) / totalSecNow else 0.0

        sb.appendLine("Túi: $bagStatus | Tốc độ: ${fmt(fePerHour)} FE/h")
        sb.appendLine("Phiên (${sessionCompletedMaps} map): ${if (totalProfitNow >= 0) "+" else ""}${fmt(totalProfitNow)} FE")

        if (lastLearnedPriceNote.isNotEmpty()) {
            sb.appendLine("📈 $lastLearnedPriceNote")
        }
        if (currentMapSpecials.isNotEmpty()) {
            sb.appendLine("★ Map: ${currentMapSpecials.joinToString(", ")}")
        }
        sb.appendLine("====================")

        val listToShow = mutableListOf<MapSummary>()
        listToShow.addAll(completedMapsHistory)
        if (hasCurrentData() || listToShow.isEmpty()) {
            if (listToShow.size >= 4) listToShow.removeAt(0)
            listToShow.add(liveSummary)
        }

        val recentMaps = listToShow.takeLast(4)
        recentMaps.forEachIndexed { idx, m ->
            if (idx > 0) sb.appendLine("--------------------")
            val status = if (m.isFinished) "Xong ${m.durationSec}s" else "Đang đi (${m.durationSec}s)"
            sb.appendLine("Map #${m.mapNumber} [$status]")
            sb.appendLine("Chi: -${fmt(m.costFe)} | FE: +${m.rawFe} | Đồ: +${fmt(m.itemsNetFe)}")
            val sign = if (m.netProfitFe >= 0) "+" else ""
            sb.append("=> Lãi: $sign${fmt(m.netProfitFe)} FE")
            if (idx < recentMaps.size - 1) sb.appendLine()
        }
        return sb.toString()
    }
    fun processLogChunk(chunk: String) {
        var changed = false
        chunk.lineSequence().forEach { line ->
            if (line.contains("LogRenderer")) return@forEach

            val sendMatch = searchSendRegex.find(line)
            if (sendMatch != null) {
                currentSocketMode = "SEND"
                currentSynId = sendMatch.groupValues[1]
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
                    if (finalizeMarketPrice(currentSynId)) {
                        changed = true
                    }
                }
                currentSocketMode = ""
                currentSynId = ""
                return@forEach
            }

            if (currentSocketMode == "SEND" && currentSynId.isNotEmpty()) {
                val refMatch = referIdRegex.find(line)
                if (refMatch != null) {
                    val baseId = refMatch.groupValues[1]
                    if (baseId != "0" && baseId != FE_BASE_ID) {
                        pendingSearchSynIds[currentSynId] = baseId
                    }
                } else if (!pendingSearchSynIds.containsKey(currentSynId)) {
                    val nameMatch = referNameRegex.find(line)
                    if (nameMatch != null) {
                        val matchedId = PriceRepository.findIdByName(nameMatch.groupValues[1])
                        if (matchedId != null && matchedId != FE_BASE_ID) {
                            pendingSearchSynIds[currentSynId] = matchedId
                        }
                    }
                }
            } else if (currentSocketMode == "RECV" && currentSynId.isNotEmpty()) {
                unitPriceEntryRegex.find(line)?.groupValues?.get(1)?.toDoubleOrNull()?.let { recvPriceList.add(it) }
                countEntryRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { recvCountList.add(it) }
            }

            if (protoStartRegex.containsMatchIn(line)) {
                isIgnoredProto = true
                return@forEach
            }
            if (protoEndRegex.containsMatchIn(line)) {
                isIgnoredProto = false
                return@forEach
            }

            if (hideoutSceneRegex.containsMatchIn(line) || (isInCombatMap && exitCombatRegex.containsMatchIn(line))) {
                if (isInCombatMap && hasCurrentData()) {
                    exportMapToTxt()
                    currentMapCount++
                    resetCurrentMapData()
                    currentMapSpecials.clear()
                }
                isInCombatMap = false
                changed = true
            } else if (portalSceneRegex.containsMatchIn(line)) {
                if (!isInCombatMap) {
                    mapStartTime = System.currentTimeMillis()
                    isInCombatMap = true
                    changed = true
                }
            }

            if (mapSpecialEventRegex.containsMatchIn(line)) {
                for ((kw, label) in specialKeywordLabels) {
                    if (line.contains(kw, ignoreCase = true) && currentMapSpecials.add(label)) {
                        changed = true
                    }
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

                if (pageId == "102" && baseId == FE_BASE_ID) {
                    feSlotAmounts[slotKey] = newBagNum
                    changed = true
                }

                if (pageId == "102" && !isIgnoredProto) {
                    if (oldNum == null && !isAddEvent) return@forEach
                    val delta = newBagNum - (oldNum ?: 0)
                    if (delta > 0) {
                        if (baseId == FE_BASE_ID) rawFeDropped += delta
                        else lootedItems[baseId] = (lootedItems[baseId] ?: 0) + delta
                        changed = true
                    } else if (delta < 0) {
                        mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + (-delta)
                        changed = true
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
                    changed = true
                }
                slotState.remove(slotKey)
                if (pageId == "102" && baseId == FE_BASE_ID) {
                    feSlotAmounts.remove(slotKey)
                    changed = true
                }
            }
        }

        if (changed) {
            onStatsUpdated(getOverlayDisplayText())
        }
    }

    private fun hasCurrentData(): Boolean =
        rawFeDropped > 0 || lootedItems.isNotEmpty() || mapCostItems.isNotEmpty()

    private fun buildCurrentSummary(isFinished: Boolean): MapSummary {
        var totalCostFe = 0.0
        mapCostItems.forEach { (id, count) ->
            totalCostFe += PriceRepository.getPrice(id) * count
        }

        var totalItemsNetFe = 0.0
        lootedItems.forEach { (id, count) ->
            totalItemsNetFe += PriceRepository.getPrice(id) * count * TAX_MULTIPLIER
        }

        val durationSec = (System.currentTimeMillis() - mapStartTime) / 1000
        val netProfit = rawFeDropped + totalItemsNetFe - totalCostFe

        return MapSummary(
            mapNumber = currentMapCount,
            costFe = totalCostFe,
            rawFe = rawFeDropped,
            itemsNetFe = totalItemsNetFe,
            netProfitFe = netProfit,
            durationSec = durationSec,
            isFinished = isFinished
        )
    }

    private fun finalizeMarketPrice(synId: String): Boolean {
        val targetBaseId = pendingSearchSynIds.remove(synId) ?: return false
        if (recvPriceList.isEmpty()) return false

        val samplePrices = recvPriceList.take(15)
        val volumeByPrice = mutableMapOf<Double, Int>()
        samplePrices.forEachIndexed { index, price ->
            if (price > 0.0) {
                val qty = if (index < recvCountList.size) recvCountList[index] else 1
                volumeByPrice[price] = (volumeByPrice[price] ?: 0) + qty
            }
        }

        val bestEntry = volumeByPrice.entries.maxWithOrNull(
            compareBy<Map.Entry<Double, Int>> { it.value }.thenBy { it.key }
        ) ?: return false

        if (bestEntry.key > 0.0) {
            PriceRepository.updatePriceFromMarket(targetBaseId, bestEntry.key)
            val itemName = PriceRepository.nameMap[targetBaseId] ?: "#$targetBaseId"
            lastLearnedPriceNote = "$itemName = ${fmt(bestEntry.key)} FE"
            return true
        }
        return false
    }

    private fun resetCurrentMapData() {
        mapStartTime = System.currentTimeMillis()
        mapCostItems.clear()
        rawFeDropped = 0
        lootedItems.clear()
    }

    fun finishSessionAndExport() {
        if (hasCurrentData()) {
            exportMapToTxt()
            currentMapCount++
            resetCurrentMapData()
            currentMapSpecials.clear()
        }
        isInCombatMap = false
        onStatsUpdated(getOverlayDisplayText())
    }

    fun exportMapToTxt() {
        if (!hasCurrentData()) return

        val summary = buildCurrentSummary(isFinished = true)
        sessionTotalProfitFe += summary.netProfitFe
        sessionTotalMapSec += summary.durationSec
        sessionCompletedMaps++
        if (completedMapsHistory.size >= 3) {
            completedMapsHistory.removeFirst()
        }
        completedMapsHistory.addLast(summary)

        val timeStamp = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.getDefault()).format(Date())
        val sb = StringBuilder()
        sb.appendLine("==================================================")
        sb.appendLine("MAP #${summary.mapNumber} | Lúc: $timeStamp | Thời gian: ${summary.durationSec}s")
        sb.appendLine("--------------------------------------------------")
        sb.appendLine("1. CHI PHÍ BẢN ĐỒ (Khoản âm): -${fmt(summary.costFe)} FE")
        mapCostItems.forEach { (id, count) ->
            val name = PriceRepository.nameMap[id] ?: "Vật phẩm #$id"
            sb.appendLine("  - $name (ID: $id) x$count : -${fmt(PriceRepository.getPrice(id) * count)} FE")
        }

        sb.appendLine("2. TỔNG FE NHẶT TRỰC TIẾP: +${fmt(summary.rawFe.toDouble())} FE")
        sb.appendLine("3. TỔNG GIÁ TRỊ VẬT PHẨM THU ĐƯỢC (Trừ 12.5% thuế): +${fmt(summary.itemsNetFe)} FE")
        lootedItems.forEach { (id, count) ->
            val name = PriceRepository.nameMap[id] ?: "Vật phẩm #$id"
            val netVal = PriceRepository.getPrice(id) * count * TAX_MULTIPLIER
            sb.appendLine("  + $name (ID: $id) x$count : ${fmt(netVal)} FE (Sau thuế)")
        }

        sb.appendLine("--------------------------------------------------")
        sb.appendLine("=> LỢI NHUẬN RÒNG MAP #${summary.mapNumber}: ${fmt(summary.netProfitFe)} FE")
        sb.appendLine("==================================================\n")

        try {
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val outFile = File(downloadDir, "TLI_Farm_Log.txt")
            outFile.appendText(sb.toString(), Charsets.UTF_8)
        } catch (_: Exception) {}
        onStatsUpdated(getOverlayDisplayText())
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)
}
