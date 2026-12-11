package com.tli.tracker

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

enum class ItemZone(val label: String) {
    BEACON("Beacon"),
    COMPASS("Compass"),
    NETHERREALM("Netherrealm"),
    DEEPSPACE("Deepspace Netherrealm"),
    DROP("Drop")
}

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

        fun classifyItem(itemId: String, itemName: String): ItemZone {
            val idNum = itemId.toLongOrNull() ?: 0L
            val lower = itemName.lowercase()
            return when {
                lower.contains("deepspace") || idNum in 5029L..5035L -> ItemZone.DEEPSPACE
                lower.contains("netherrealm") || lower.contains("resonance") || idNum in 5020L..5028L -> ItemZone.NETHERREALM
                lower.contains("compass") || lower.contains("probe") || idNum in 10100L..10999L -> ItemZone.COMPASS
                lower.contains("beacon") || idNum in 20100L..20999L -> ItemZone.BEACON
                else -> ItemZone.DROP
            }
        }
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
    private val fightUiReasonRegex = Regex(
        """FightUIVisibleMgr@SetFightUIVisible\s*=\s*(true|false)(?:,\s*VisibleReason\s*=\s*([A-Za-z0-9_]+))?"""
    )
    private val hideoutSceneRegex = Regex(
        """(?:LoadMap:|OpenLevel|SeamlessTravel|CurrentMap|MapName|LevelName|SceneName).*?(?:Hideout|MainHall|PlayerHouse|Home|Town|MainCity|SafeZone|Hub|EmberRest|Sanctuary|Shelter)""",
        RegexOption.IGNORE_CASE
    )
    private val reconnectSceneRegex = Regex(
        """(?:Log file open|LoadMap:\s*/Game/HotUpdate/InitScene)""",
        RegexOption.IGNORE_CASE
    )

    private var isInCombatMap = false
    private var isReconnecting = false
    private var leftCombatUiPending = false
    private var pendingLeaveTimeMs = 0L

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

    // Mở rộng nhận diện mọi dòng buff/cơ chế đặc biệt của map (cả trong map & lúc kích hoạt cổng)
    private val mapSpecialEventRegex = Regex(
        """(?:LevelEvent|DungeonMechanic|DungeonAffix|MapAffix|SpawnPlay|MapMechanic|GameplayEvent|SubPlay|AddBuff|FightMgr|EMapTreasureChest|Play_Obj_Portal_S|Shrine|Altar|Affix)[^\r\n]*""",
        RegexOption.IGNORE_CASE
    )
    private val specialKeywordLabels = listOf(
        "EMapTreasureChest" to "🎁 Rương Kho Báu",
        "TreasureChest" to "🎁 Rương Kho Báu",
        "Agony" to "⛩️ Shrine of Agony",
        "Shrine" to "⛩️ Điện Thờ (Shrine)",
        "Mystery" to "🎁 Mystery Chests",
        "Disciple" to "⚔️ War Disciples",
        "Treasure" to "💰 Quái Kho Báu",
        "Goblin" to "💰 Quái Kho Báu",
        "Wandering" to "👻 Quái Lang Thang",
        "Mist" to "🌫️ Sương Mù",
        "Divine" to "✨ Thần Linh",
        "GodOfWar" to "⚔️ Chiến Thần",
        "Goddess" to "🌟 Nữ Thần",
        "Hunting" to "🏹 Săn Bắn",
        "Machine" to "⚙️ Cỗ Máy",
        "Tartarus" to "🌀 Tartarus",
        "Arcana" to "🔮 Arcana",
        "Dream" to "🌙 Mộng Cảnh",
        "Nightmare" to "🌙 Mộng Cảnh",
        "DarkSurge" to "🌊 Hắc Triều",
        "Cube" to "🎲 Khối Lập Phương",
        "Aeterna" to "🏛️ Aeterna",
        "Clockwork" to "🕰️ Búp Bê Dây Cót",
        "Frozen" to "❄️ Băng Tuyết",
        "Canvas" to "🎨 Họa Đô",
        "Outlaw" to "🤠 Ngoài Vòng Pháp Luật",
        "Sandlord" to "🏜️ Chúa Tể Cát",
        "Overrealm" to "🌌 Ngoại Giới",
        "Portal_S9" to "🌀 Sự Kiện Mùa (S9)"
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
        leftCombatUiPending = false
        currentMapSpecials.clear()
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

        if (leftCombatUiPending && !isReconnecting && (now - pendingLeaveTimeMs > 5000L)) {
            if (completeCurrentMapIfNeeded()) {
                changed = true
            }
        }

        chunk.lineSequence().forEach { line ->
            if (line.contains("LogRenderer")) return@forEach

            if (reconnectSceneRegex.containsMatchIn(line)) {
                isReconnecting = true
                leftCombatUiPending = false
                isIgnoredProto = false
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

            val uiMatch = fightUiReasonRegex.find(line)
            if (hideoutSceneRegex.containsMatchIn(line)) {
                isReconnecting = false
                if (completeCurrentMapIfNeeded()) {
                    changed = true
                }
            } else if (uiMatch != null) {
                val isVisible = uiMatch.groupValues.getOrElse(1) { "" } == "true"
                val reason = uiMatch.groupValues.getOrElse(2) { "" }
                if (!isVisible) {
                    if (isInCombatMap && !isReconnecting) {
                        leftCombatUiPending = true
                        pendingLeaveTimeMs = System.currentTimeMillis()
                    }
                } else {
                    isReconnecting = false
                    if (reason == "PortalLevelScene") {
                        leftCombatUiPending = false
                        if (!isInCombatMap) {
                            if (mapCostItems.isEmpty()) {
                                mapStartTime = System.currentTimeMillis()
                            }
                            isInCombatMap = true
                            changed = true
                        }
                    } else if (reason.isNotEmpty()) {
                        if (completeCurrentMapIfNeeded()) {
                            changed = true
                        }
                    }
                }
            }

            // Bắt buff rơi đặc biệt của map (cả ngay lúc mở map chuẩn bị vào cổng lẫn khi đang trong map)
            if ((isInCombatMap || mapCostItems.isNotEmpty()) && mapSpecialEventRegex.containsMatchIn(line)) {
                for ((kw, label) in specialKeywordLabels) {
                    if (line.contains(kw, ignoreCase = true) && currentMapSpecials.add(label)) {
                        changed = true
                    }
                }
            }

            // Theo dõi mọi ngăn túi (PageId 102 = Túi chính, 103/104/106 = Túi nguyên liệu / La bàn / Beacon)
            val addOrUpdateMatch = itemAddOrUpdateRegex.find(line)
            if (addOrUpdateMatch != null) {
                val baseId = addOrUpdateMatch.groupValues.getOrElse(1) { "" }
                val newBagNum = addOrUpdateMatch.groupValues.getOrElse(2) { "0" }.toIntOrNull() ?: 0
                val pageId = addOrUpdateMatch.groupValues.getOrElse(3) { "" }
                val slotId = addOrUpdateMatch.groupValues.getOrElse(4) { "" }

                val slotKey = "${pageId}_${slotId}"
                val isAddEvent = line.contains("ItemChange@ Add")
                val oldNum = slotState[slotKey]
                slotState[slotKey] = newBagNum

                if (baseId == FE_BASE_ID) {
                    feSlotAmounts[slotKey] = newBagNum
                    changed = true
                }

                if (!isIgnoredProto && !isReconnecting) {
                    val name = PriceRepository.nameMap[baseId] ?: ""
                    val zone = classifyItem(baseId, name)

                    if (oldNum == null && !isAddEvent) {
                        // Lần đầu thấy vật phẩm mở map bị trừ (chưa có trong slotState) -> Tính tiêu hao 1 đơn vị
                        if (zone != ItemZone.DROP && baseId != FE_BASE_ID) {
                            mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + 1
                            changed = true
                        }
                        return@forEach
            // Chỉ kết thúc map khi thực sự về Hideout/Thành chính (bỏ qua PortalLevelScene & UsePortal trong map)
            val uiMatch = fightUiReasonRegex.find(line)
            if (hideoutSceneRegex.containsMatchIn(line)) {
                isReconnecting = false
                if (completeCurrentMapIfNeeded()) {
                    changed = true
                }
            } else if (uiMatch != null) {
                val isVisible = uiMatch.groupValues.getOrElse(1) { "" } == "true"
                val reason = uiMatch.groupValues.getOrElse(2) { "" }
                if (isVisible) {
                    isReconnecting = false
                    if (reason == "PortalLevelScene" || reason == "UsePortal") {
                        // Đang ở trong map hoặc đi qua cổng dịch chuyển nội bộ -> Giữ nguyên tiến trình map
                        if (!isInCombatMap) {
                            if (mapCostItems.isEmpty()) {
                                mapStartTime = System.currentTimeMillis()
                            }
                            isInCombatMap = true
                            changed = true
                        }
                    } else if (reason.contains("Hideout", ignoreCase = true) ||
                        reason.contains("Town", ignoreCase = true) ||
                        reason.contains("MainHall", ignoreCase = true) ||
                        reason.contains("Home", ignoreCase = true) ||
                        reason.contains("City", ignoreCase = true)
                    ) {
                        if (completeCurrentMapIfNeeded()) {
                            changed = true
                        }
                    }
                }
            }

            if ((isInCombatMap || mapCostItems.isNotEmpty()) && mapSpecialEventRegex.containsMatchIn(line)) {
                for ((kw, label) in specialKeywordLabels) {
                    if (line.contains(kw, ignoreCase = true) && currentMapSpecials.add(label)) {
                        changed = true
                    }
                }
            }

            // Chỉ theo dõi túi đồ nhân vật (PageId 102 = Túi chính, 103/104/106 = Túi nguyên liệu), bỏ qua Rương chứa đồ (PageId >= 200)
            val addOrUpdateMatch = itemAddOrUpdateRegex.find(line)
            if (addOrUpdateMatch != null) {
                val baseId = addOrUpdateMatch.groupValues.getOrElse(1) { "" }
                val newBagNum = addOrUpdateMatch.groupValues.getOrElse(2) { "0" }.toIntOrNull() ?: 0
                val pageId = addOrUpdateMatch.groupValues.getOrElse(3) { "" }
                val slotId = addOrUpdateMatch.groupValues.getOrElse(4) { "" }

                val pageNum = pageId.toIntOrNull() ?: 0
                val isPlayerBag = pageNum in 102..110
                if (!isPlayerBag) return@forEach

                val slotKey = "${pageId}_${slotId}"
                val isAddEvent = line.contains("ItemChange@ Add")
                val oldNum = slotState[slotKey]
                slotState[slotKey] = newBagNum

                // Chỉ tính FE nằm trong túi đồ chính (PageId == "102"), không tính nhầm FE trong rương đồ
                if (pageId == "102" && baseId == FE_BASE_ID) {
                    feSlotAmounts[slotKey] = newBagNum
                    changed = true
                }

                if (!isIgnoredProto && !isReconnecting) {
                    val name = PriceRepository.nameMap[baseId] ?: ""
                    val zone = classifyItem(baseId, name)

                    if (oldNum == null && !isAddEvent) {
                        if (zone != ItemZone.DROP && baseId != FE_BASE_ID) {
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
                        if (zone != ItemZone.DROP || pageId != "102") {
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
                if (pageNum !in 102..110) return@forEach

                val slotKey = "${pageId}_${slotId}"
                val oldNum = slotState[slotKey] ?: 1

                if (!isIgnoredProto && !isReconnecting && oldNum > 0 && baseId != FE_BASE_ID) {
                    val name = PriceRepository.nameMap[baseId] ?: ""
                    val zone = classifyItem(baseId, name)
                    if (zone != ItemZone.DROP || pageId != "102") {
                        mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + oldNum
                        changed = true
                    }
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

    fun finishSessionAndExport() {
        if (hasCurrentData()) {
            exportMapToTxt()
            currentMapCount++
            resetCurrentMapData()
        }
        currentMapSpecials.clear()
        isInCombatMap = false
        leftCombatUiPending = false
        onStatsUpdated(getOverlayDisplayText())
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
            val zone = classifyItem(id, name)
            sb.appendLine("  - [${zone.label}] $name (ID: $id) x$count : -${fmt(PriceRepository.getPrice(id) * count)} FE")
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
