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
    private val protoStartEquipRegex = Regex(
        """ItemChange@ ProtoName=(MoveWareHouseItems|Xchg\w*|Booth\w*|Mail\w*|Equip\w*|UnEquip\w*|PutOn\w*|TakeOff\w*|Destiny\w*|Fate\w*) start""",
        RegexOption.IGNORE_CASE
    )
    private val protoEndEquipRegex = Regex(
        """ItemChange@ ProtoName=(MoveWareHouseItems|Xchg\w*|Booth\w*|Mail\w*|Equip\w*|UnEquip\w*|PutOn\w*|TakeOff\w*|Destiny\w*|Fate\w*) end""",
        RegexOption.IGNORE_CASE
    )
    private val mapOpenStartRegex = Regex("""ItemChange@ ProtoName=Spv3Open start""", RegexOption.IGNORE_CASE)
    private val mapOpenEndRegex = Regex("""ItemChange@ ProtoName=Spv3Open end""", RegexOption.IGNORE_CASE)

    // Chỉ bắt duy nhất LogLoad: LoadMap: của Unreal Engine để tránh kích hoạt 2 lần
    private val hideoutLoadMapRegex = Regex(
        """LogLoad:\s*LoadMap:.*?(?:/01SD/|BiNanSuo|YuJinZhiXi|Hideout|MainHall|Town|EmberRest)""",
        RegexOption.IGNORE_CASE
    )
    private val combatLoadMapRegex = Regex(
        """LogLoad:\s*LoadMap:\s*/Game/Art/(?!Maps/01SD|.*(?:BiNanSuo|YuJinZhiXi|Hideout|InitScene|Login))""",
        RegexOption.IGNORE_CASE
    )
    private val reconnectSceneRegex = Regex(
        """(?:Log file open|LoadMap:\s*/Game/HotUpdate/InitScene)""",
        RegexOption.IGNORE_CASE
    )

    private var isInCombatMap = false
    private var combatEnterTimeMs = 0L
    private var isReconnecting = false
    private var isOpeningMapProto = false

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
    private var lastLearnedPriceTimeMs = 0L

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

    private val completedMapsHistory = java.util.ArrayDeque<MapSummary>()
    private var sessionTotalProfitFe = 0.0
    private var sessionTotalMapSec = 0L
    private var sessionCompletedMaps = 0

    private val mapSpecialEventRegex = Regex(
        // Chỉ bắt các phụ tố rơi ngẫu nhiên đặc biệt (loại bỏ hoàn toàn mô tả mặc định của map)
    private val mapSpecialEventRegex = Regex(
        """(?:\+Description\s*\[|EMapTreasureChest|UI_S16_(?:Red|Color)_Chest)[^\r\n]*""",
        RegexOption.IGNORE_CASE
    )
    private val specialKeywordLabels = listOf(
        "UI_S16_Color_Chest" to "🌈 Rương Cầu Vồng",
        "UI_S16_Red_Chest" to "🟥 Rương Đỏ",
        "Shrine of Agony" to "⛩️ Shrine of Agony",
        "Shrine of Greed" to "⛩️ Shrine of Greed",
        "Shrine" to "⛩️ Điện Thờ (Shrine)",
        "Mystery Chest" to "🎁 Mystery Chests",
        "Traveler Chest" to "🧳 Rương Lữ Khách",
        "Plane Watcher Chest" to "👁️ Rương Watcher",
        "EMapTreasureChest" to "🎁 Rương Kho Báu",
        "Treasure Chest" to "🎁 Rương Kho Báu",
        "Treasure Goblin" to "💰 Quái Kho Báu",
        "War Disciple" to "⚔️ War Disciples",
        "Blessed" to "✨ Quái Hiếm Ban Phước",
        "Possessed" to "👻 Quái Bị Ám",
        "Rare Monster" to "👾 Tăng Quái Hiếm",
        "Drop Quantity" to "📈 Tăng Số Lượng Rơi",
        "Drop Rarity" to "💎 Tăng Độ Hiếm Rơi",
        "replicated" to "♊ Nhân Đôi Rơi Đồ",
        "Lucky" to "🍀 May Mắn (Lucky)",
        "Beacon" to "🧭 Rơi Beacon",
        "Compass" to "🧭 Rơi La Bàn"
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

        sb.appendLine("Túi: $bagStatus | ${fmt(fePerHour)} FE/h")
        sb.appendLine("Phiên (${sessionCompletedMaps} map): ${if (totalProfitNow >= 0) "+" else ""}${fmt(totalProfitNow)} FE")

        if (lastLearnedPriceNote.isNotEmpty()) {
            if (System.currentTimeMillis() - lastLearnedPriceTimeMs <= 1000L) {
                sb.appendLine("📈 $lastLearnedPriceNote")
            } else {
                lastLearnedPriceNote = ""
            }
        }

        val specialText = if (currentMapSpecials.isEmpty()) "Trống" else currentMapSpecials.joinToString(", ")
        sb.appendLine("★ Map: $specialText")
        sb.appendLine("====================")

        val listToShow = mutableListOf<MapSummary>()
        completedMapsHistory.lastOrNull()?.let { listToShow.add(it) }
        if (hasCurrentData() || listToShow.isEmpty()) {
            listToShow.add(liveSummary)
        }

        val recentMaps = listToShow.takeLast(2)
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

    fun onTick() {
        val now = System.currentTimeMillis()
        if (lastLearnedPriceNote.isNotEmpty() && now - lastLearnedPriceTimeMs > 1000L) {
            lastLearnedPriceNote = ""
            onStatsUpdated(getOverlayDisplayText())
        }
    }

    private fun completeCurrentMapIfNeeded(): Boolean {
        currentMapSpecials.clear()
        // Chỉ chốt map khi đã thực sự ở trong map đánh quái (tránh tạo map ma 12s lúc đang mở cổng ở Hideout)
        if (isInCombatMap && hasCurrentData()) {
            exportMapToTxt()
            currentMapCount++
            resetCurrentMapData()
            isInCombatMap = false
            return true
        }
        isInCombatMap = false
        return false
    }
        fun processLogChunk(chunk: String) {
        var changed = false
        val now = System.currentTimeMillis()

        if (lastLearnedPriceNote.isNotEmpty() && now - lastLearnedPriceTimeMs > 1000L) {
            lastLearnedPriceNote = ""
            changed = true
        }

        chunk.lineSequence().forEach { line ->
            if (line.contains("LogRenderer")) return@forEach

            // Khi mất kết nối / mở lại game -> Giữ nguyên tiến trình map hiện tại, chỉ làm mới bộ đệm slotState
            if (reconnectSceneRegex.containsMatchIn(line)) {
                isReconnecting = true
                isIgnoredProto = false
                isOpeningMapProto = false
                slotState.clear()
                return@forEach
            }

            val sendMatch = searchSendRegex.find(line)
            if (sendMatch != null) {
                currentSocketMode = "SEND"
                currentSynId = sendMatch.groupValues.getOrElse(1) { "" }
                return@forEach
            }

            val recvMatch = searchRecvRegex.find(line)
            if (recvMatch != null) {
                currentSocketMode = "RECV"
                currentSynId = recvMatch.groupValues.getOrElse(1) { "" }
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
                    val baseId = refMatch.groupValues.getOrElse(1) { "" }
                    if (baseId.isNotEmpty() && baseId != "0" && baseId != FE_BASE_ID) {
                        pendingSearchSynIds[currentSynId] = baseId
                    }
                } else if (!pendingSearchSynIds.containsKey(currentSynId)) {
                    val nameMatch = referNameRegex.find(line)
                    if (nameMatch != null) {
                        val rawName = nameMatch.groupValues.getOrElse(1) { "" }
                        val matchedId = PriceRepository.findIdByName(rawName)
                        if (matchedId != null && matchedId != FE_BASE_ID) {
                            pendingSearchSynIds[currentSynId] = matchedId
                        }
                    }
                }
            } else if (currentSocketMode == "RECV" && currentSynId.isNotEmpty()) {
                unitPriceEntryRegex.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { recvPriceList.add(it) }
                countEntryRegex.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { recvCountList.add(it) }
            }

            if (protoStartRegex.containsMatchIn(line)) {
                isIgnoredProto = true
                return@forEach
            }
            if (protoEndRegex.containsMatchIn(line)) {
                isIgnoredProto = false
                return@forEach
            }

            if (mapOpenStartRegex.containsMatchIn(line)) {
                isOpeningMapProto = true
                return@forEach
            }
            if (mapOpenEndRegex.containsMatchIn(line)) {
                isOpeningMapProto = false
                return@forEach
            }

            if (hideoutLoadMapRegex.containsMatchIn(line)) {
                // Chỉ kết thúc map khi thực sự đã đi trong map đánh quái (isInCombatMap == true)
                // Nếu mới đăng nhập lại ở Hideout (isReconnecting == true) thì không chốt nhầm
                if (!isReconnecting && isInCombatMap) {
                    if (completeCurrentMapIfNeeded()) {
                        changed = true
                    }
                }
                isReconnecting = false
            } else if (combatLoadMapRegex.containsMatchIn(line)) {
                isReconnecting = false
                if (!isInCombatMap) {
                    if (mapCostItems.isEmpty()) {
                        mapStartTime = System.currentTimeMillis()
                    }
                    combatEnterTimeMs = System.currentTimeMillis()
                    currentMapSpecials.clear()
                    isInCombatMap = true
                    changed = true
                }
            }

                        if (isInCombatMap && mapSpecialEventRegex.containsMatchIn(line) &&
                !line.contains("synchronized with the stage level", ignoreCase = true)
            ) {
                for ((kw, label) in specialKeywordLabels) {
                    if (line.contains(kw, ignoreCase = true) && currentMapSpecials.add(label)) {
                        changed = true
                    }
                }
            }

            val addOrUpdateMatch = itemAddOrUpdateRegex.find(line)
            if (addOrUpdateMatch != null) {
                val baseId = addOrUpdateMatch.groupValues.getOrElse(1) { "" }
                val newBagNum = addOrUpdateMatch.groupValues.getOrElse(2) { "0" }.toIntOrNull() ?: 0
                val pageId = addOrUpdateMatch.groupValues.getOrElse(3) { "" }
                val slotId = addOrUpdateMatch.groupValues.getOrElse(4) { "" }

                val pageNum = pageId.toIntOrNull() ?: 0
                if (pageNum !in 100..110) return@forEach

                val slotKey = "${pageId}_${slotId}"
                val isAddEvent = line.contains("ItemChange@ Add")
                val oldNum = slotState[slotKey]
                slotState[slotKey] = newBagNum

                if (pageId == "102" && baseId == FE_BASE_ID) {
                    feSlotAmounts[slotKey] = newBagNum
                    changed = true
                }

                if (!isIgnoredProto && !isReconnecting) {
                    if (oldNum == null && !isAddEvent) {
                        // Chỉ tính chi phí khi đang ở trong gói mở bản đồ Spv3Open (tránh tính nhầm khi mở túi đồ)
                        if (isOpeningMapProto && baseId != FE_BASE_ID) {
                            mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + 1
                            changed = true
                        }
                        return@forEach
                    }

                    val delta = newBagNum - (oldNum ?: 0)
                    if (delta > 0) {
                        if (pageId == "102" && baseId == FE_BASE_ID) rawFeDropped += delta
                        else if (baseId != FE_BASE_ID) lootedItems[baseId] = (lootedItems[baseId] ?: 0) + delta
                        changed = true
                    } else if (delta < 0 && baseId != FE_BASE_ID) {
                        // Chỉ trừ vào chi phí map khi tiêu hao trong gói Spv3Open
                        if (isOpeningMapProto) {
                            mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + (-delta)
                            changed = true
                        }
                    }
                }
            }

            val delMatch = itemDelRegex.find(line)
            if (delMatch != null) {
                val baseId = delMatch.groupValues.getOrElse(1) { "" }
                val pageId = delMatch.groupValues.getOrElse(2) { "" }
                val slotId = delMatch.groupValues.getOrElse(3) { "" }

                val pageNum = pageId.toIntOrNull() ?: 0
                if (pageNum !in 100..110) return@forEach

                val slotKey = "${pageId}_${slotId}"
                val oldNum = slotState[slotKey] ?: 1

                if (!isIgnoredProto && !isReconnecting && oldNum > 0 && baseId != FE_BASE_ID && isOpeningMapProto) {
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
            lastLearnedPriceTimeMs = System.currentTimeMillis()
            return true
        }
        return false
    }

    private fun resetCurrentMapData() {
        mapStartTime = System.currentTimeMillis()
        mapCostItems.clear()
        rawFeDropped = 0
        lootedItems.clear()
        currentMapSpecials.clear()
    }

    fun exportMapToTxt() {
        if (!hasCurrentData()) return

        val summary = buildCurrentSummary(isFinished = true)
        sessionTotalProfitFe += summary.netProfitFe
        sessionTotalMapSec += summary.durationSec
        sessionCompletedMaps++
        if (completedMapsHistory.size >= 1) {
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
            sb.appendLine("  - [${zone.label}] $name (ID: $id) x$count : -${fmt(PriceRepository.getPrice(id) * count)} FE")
        }

        sb.appendLine("2. TỔNG FE NHẶT TRỰC TIẾP: +${fmt(summary.rawFe.toDouble())} FE")
        sb.appendLine("3. TỔNG GIÁ TRỊ VẬT PHẨM THU ĐƯỢC (Trừ 12.5% thuế): +${fmt(summary.itemsNetFe)} FE")
        lootedItems.forEach { (id, count) ->
            val name = PriceRepository.nameMap[id] ?: "Vật phẩm #$id"
            val netVal = PriceRepository.getPrice(id) * count * TAX_MULTIPLIER
            sb.appendLine("  - $name (ID: $id) x$count : -${fmt(PriceRepository.getPrice(id) * count)} FE")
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
