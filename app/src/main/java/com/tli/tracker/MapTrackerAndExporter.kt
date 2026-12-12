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

        // Bắt sự kiện thêm hoặc cập nhật số lượng vật phẩm trong túi
    private val itemAddOrUpdateRegex = Regex(
        """ItemChange@ (?:Add|Update) Id=(\d+)_[^\s]+ BagNum=(\d+) in PageId=(\d+) SlotId=(\d+)"""
    )
    // Bắt sự kiện xóa vật phẩm khỏi ô túi
    private val itemDelRegex = Regex(
        """ItemChange@ Delete Id=(\d+)_[^\s]+ in PageId=(\d+) SlotId=(\d+)"""
    )
    // Bỏ qua các thao tác kho, chợ, trang bị, đổi mảnh (ExchangeItem) và sắp xếp túi (ResetItemsLayout)
    private val protoStartRegex = Regex(
        """ItemChange@ ProtoName=(MoveWareHouseItems\w*|Xchg\w*|Booth\w*|Mail\w*|Equip\w*|UnEquip\w*|PutOn\w*|TakeOff\w*|Destiny\w*|Fate\w*|ExchangeItem|ResetItemsLayout) start""",
        RegexOption.IGNORE_CASE
    )
    private val protoEndRegex = Regex(
        """ItemChange@ ProtoName=(MoveWareHouseItems\w*|Xchg\w*|Booth\w*|Mail\w*|Equip\w*|UnEquip\w*|PutOn\w*|TakeOff\w*|Destiny\w*|Fate\w*|ExchangeItem|ResetItemsLayout) end""",
        RegexOption.IGNORE_CASE
    )
    // Gói tin tiêu hao la bàn, beacon, resonance khi mở cổng map
    private val mapOpenStartRegex = Regex("""ItemChange@ ProtoName=Spv3Open start""", RegexOption.IGNORE_CASE)
    private val mapOpenEndRegex = Regex("""ItemChange@ ProtoName=Spv3Open end""", RegexOption.IGNORE_CASE)

    // Nhận diện về Hideout (Thành chính / Trú ẩn)
    private val hideoutLoadMapRegex = Regex(
        """LogLoad:\s*LoadMap:.*?(?:/01SD/XZ_|BiNanSuo|YuJinZhiXi|Hideout|MainHall|Town|EmberRest)""",
        RegexOption.IGNORE_CASE
    )
    // Nhận diện TẤT CẢ các map đánh quái & tầng sự kiện (Map chính, Overrealm nhiều tầng, Void Sea, Tarot, Nhà tù...)
    // Loại trừ Hideout (XZ_), InitScene và LoginScene
    private val combatOrEventMapRegex = Regex(
        """LogLoad:\s*LoadMap:\s*/Game/Art/(?!Maps/01SD/XZ_|UIV2/Login|.*(?:BiNanSuo|YuJinZhiXi|Hideout|InitScene|LoginScene))""",
        RegexOption.IGNORE_CASE
    )
    // Nhận diện mất kết nối, đăng xuất hoặc khởi động lại game
    private val reconnectSceneRegex = Regex(
        """(?:Log file open|LoadMap:\s*/Game/HotUpdate/InitScene|LoadMap:.*LoginScene)""",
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

        // Bắt mã ID phụ tố map (+Id [số]) và Object Rương Kho Báu trong engine (EMapTreasureChest)
    private val mapAffixIdRegex = Regex("""\+Id\s*\[(\d{5,9})\]""")
    private val mapChestObjectRegex = Regex("""EMapTreasureChest""", RegexOption.IGNORE_CASE)

    // Bảng ánh xạ Mã ID Buff Map thuần túy -> Nhãn hiển thị (Hoạt động chuẩn mọi ngôn ngữ)
    private val specialAffixIdLabels = mapOf(
        "6100003" to "💰 Quái Ma Pháp Kho Báu",
        "296021" to "🎁 3 Rương Bí Ẩn",
        "6100007" to "🌀 Cổng Rift Hiếm",
        "6100010" to "👾 +3 Quái Hiếm Ban Phước",
        "6100001" to "👾 +1 Quái Hiếm Ban Phước",
        "6100011" to "🍬 +5 Bầy Quái Disciple",
        "215500" to "💎 +50% Đồ Quý"
    )

    private val currentMapSpecials = mutableSetOf<String>()

    // Bộ đệm ghi lại các dòng phụ tố đặc biệt ra file TLI_Special_Affixes_Log.txt (chống trùng lặp)
    private var lastSeenDescription = ""
    private val recordedAffixIds = mutableSetOf<String>()
    private val descriptionExtractRegex = Regex("""\+Description\s*\[([^\]]+)\]""")
    private val ignoreCombatAffixRegex = Regex(
        """(?:Max Life|Physical Damage|Elemental Damage|Cold Damage|Fire Damage|Lightning Damage|Critical Strike|Armor|Evasion|Slow|Numbed|Paralyzed|Cursed|Blessing|In Netherrealm stages|affix_class|map_modifier|synchronized with the stage|Void Sea|Tartarus|Operating Theater|Trial:|Plane Anchor|tarot cards|Vorax|Overrealm|Mistville|TOWER|Dream Lotus|Clockwork Ballet|Creation Engines|Dark Surge|Snow Monster|Traveler|Plane Watcher|Compass|Ember|Memory Scrap|HP tối đa|Kháng|Sát thương|Lời Nguyền|Trong Ải Dị Giới)""",
        RegexOption.IGNORE_CASE
    )

    init {
        loadRecordedAffixIds()
    }

    private fun formatDuration(totalSec: Long): String {
        val mins = totalSec / 60
        val secs = totalSec % 60
        return if (mins > 0) {
            String.format(Locale.US, "%dm %02ds", mins, secs)
        } else {
            "${secs}s"
        }
    }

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

        // Luôn hiển thị dòng ★ Map: nếu không có sự kiện đặc biệt thì hiện "Trống"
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
            val timeStr = formatDuration(m.durationSec)
            val status = if (m.isFinished) "Xong $timeStr" else "Đang đi ($timeStr)"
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
        var needRefresh = false

        if (lastLearnedPriceNote.isNotEmpty() && now - lastLearnedPriceTimeMs > 1000L) {
            lastLearnedPriceNote = ""
            needRefresh = true
        }
    if (isInCombatMap) {
            needRefresh = true
        }

        if (needRefresh) {
            onStatsUpdated(getOverlayDisplayText())
        }
    }
        private fun completeCurrentMapIfNeeded(): Boolean {
        currentMapSpecials.clear()
        lastSeenDescription = ""
        // Chỉ chốt sổ và lưu file TXT khi đã thực sự ở trong map và có dữ liệu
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

                      // Bắt đầu mở cổng map (Spv3Open) -> Nếu còn dữ liệu map cũ chưa chốt thì chốt ngay để chống cộng dồn x2 chi phí
                        // Bắt đầu mở cổng map mới (Spv3Open) -> Chốt map cũ nếu trước đó bị rớt mạng bỏ dở
            if (mapOpenStartRegex.containsMatchIn(line)) {
                if (hasCurrentData() && !isInCombatMap) {
                    exportMapToTxt()
                    currentMapCount++
                    resetCurrentMapData()
                }
                isOpeningMapProto = true
                return@forEach
            }
            if (mapOpenEndRegex.containsMatchIn(line)) {
                isOpeningMapProto = false
                return@forEach
            }

            // 1. Khi load về Thành chính (Hideout)
            if (hideoutLoadMapRegex.containsMatchIn(line)) {
                // CHỈ chốt map khi về thành bình thường (không phải vừa bị rớt mạng / logout)
                if (!isReconnecting && isInCombatMap) {
                    if (completeCurrentMapIfNeeded()) {
                        changed = true
                    }
                }
                isReconnecting = false
                isInCombatMap = false
            } 
            // 2. Khi vào Map đánh quái hoặc chuyển qua lại giữa các tầng cổng Overrealm
            else if (combatOrEventMapRegex.containsMatchIn(line)) {
                isReconnecting = false
                // Nếu đã ở trong map (isInCombatMap == true) thì giữ nguyên bộ đếm, không tách map khi qua tầng Overrealm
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

                        // Quét phụ tố đặc biệt bằng Mã ID (chuẩn xác cho mọi ngôn ngữ) & lưu mẫu ra file TXT
            if (isInCombatMap) {
                if (mapChestObjectRegex.containsMatchIn(line)) {
                    if (currentMapSpecials.add("🎁 Rương Kho Báu")) {
                        changed = true
                    }
                }

                // Lưu tạm dòng mô tả để ghép cặp với +Id ở dòng kế tiếp
                val descMatch = descriptionExtractRegex.find(line)
                if (descMatch != null) {
                    lastSeenDescription = descMatch.groupValues[1]
                }

                val affixMatch = mapAffixIdRegex.find(line)
                if (affixMatch != null) {
                    val affixId = affixMatch.groupValues[1]
                    val label = specialAffixIdLabels[affixId]

                    if (label != null) {
                        if (currentMapSpecials.add(label)) {
                            changed = true
                        }
                        // Ghi lại cả các ID đã nhận diện (1 lần duy nhất) để tiện đối chiếu
                        if (recordedAffixIds.add(affixId)) {
                            saveSpecialAffixToFile(affixId, lastSeenDescription, "ĐÃ CÓ -> $label")
                        }
                    } else if (lastSeenDescription.isNotEmpty() &&
                        !ignoreCombatAffixRegex.containsMatchIn(lastSeenDescription) &&
                        recordedAffixIds.add(affixId)
                    ) {
                        // Ghi lại các ID buff map mới lạ (đã loại bỏ stat chiến đấu & sự kiện lối chơi)
                        saveSpecialAffixToFile(affixId, lastSeenDescription, "MỚI")
                    }
                    lastSeenDescription = ""
                }
            }

                        // Khi game đồng bộ lại toàn bộ túi đồ lúc đăng nhập -> Chỉ cập nhật mốc slotState, không tính là nhặt/chi
            if (line.contains("ItemChange@ Reset PageId=")) {
                isReconnecting = false
                return@forEach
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
                // Chỉ tính toán lãi/lỗ khi KHÔNG nằm trong gói đồng bộ túi đồ (Reset) và KHÔNG nằm trong gói giao dịch/đổi đồ
                if (!isIgnoredProto && !isReconnecting) {
                    if (oldNum == null && !isAddEvent) {
                        // Lần đầu thấy item này cập nhật số lượng (do vừa log in xong) -> Chỉ lưu mốc slotState
                        // Trừ trường hợp đang nằm trực tiếp trong gói mở cổng Spv3Open
                        if (isOpeningMapProto && baseId != FE_BASE_ID) {
                            mapCostItems[baseId] = (mapCostItems[baseId] ?: 0) + 1
                            changed = true
                        }
                        return@forEach
                    }

                    val delta = newBagNum - (oldNum ?: 0)
                    if (delta > 0) {
                        // Chỉ tính đồ nhặt được khi đang ở trong map (tránh tính nhầm đồ nhận từ thư/NPC ở Hideout)
                        if (isInCombatMap) {
                            if (pageId == "102" && baseId == FE_BASE_ID) rawFeDropped += delta
                            else if (baseId != FE_BASE_ID) lootedItems[baseId] = (lootedItems[baseId] ?: 0) + delta
                            changed = true
                        }
                    } else if (delta < 0 && baseId != FE_BASE_ID) {
                        // Chỉ trừ vào chi phí map khi tiêu hao trực tiếp trong gói mở bản đồ Spv3Open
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
        lastSeenDescription = ""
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
        sb.appendLine("MAP #${summary.mapNumber} | Lúc: $timeStamp | Thời gian: ${formatDuration(summary.durationSec)}")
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

        private fun loadRecordedAffixIds() {
        try {
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val outFile = File(downloadDir, "TLI_Special_Affixes_Log.txt")
            if (!outFile.exists()) return
            val idExtract = Regex("""^\s*"(\d+)"\s*to""")
            outFile.forEachLine(Charsets.UTF_8) { line ->
                idExtract.find(line)?.groupValues?.getOrNull(1)?.let { recordedAffixIds.add(it) }
            }
        } catch (_: Exception) {}
    }

    private fun saveSpecialAffixToFile(affixId: String, description: String, status: String) {
        try {
            val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val outFile = File(downloadDir, "TLI_Special_Affixes_Log.txt")
            val descText = description.ifEmpty { "(Không có mô tả text)" }
            outFile.appendText("\"$affixId\" to \"$descText\", // [$status]\n", Charsets.UTF_8)
        } catch (_: Exception) {}
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.2f", value)
}
