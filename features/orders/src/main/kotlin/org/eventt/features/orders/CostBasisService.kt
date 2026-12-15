package org.eventt.features.orders

import org.eventt.core.database.InventoryAdjustmentDao
import org.eventt.core.database.OrderHistoryDao
import org.eventt.core.database.WalletDao
import org.eventt.core.model.utcToLocalDateTime
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

object CostBasisService {
    // Sales tax and broker fee rates for a character, loaded from settings.
    data class TaxConfig(
        val salesTaxPct: Double = 8.0,
        val brokerFeePct: Double = 3.0,
    ) {
        // Multiplier applied to buy price to get true acquisition cost (price + broker fee).
        val buyMultiplier: Double = 1.0 + brokerFeePct / 100.0

        // Multiplier applied to sell price to get net revenue (price − sales tax − broker fee).
        val sellMultiplier: Double = 1.0 - (salesTaxPct + brokerFeePct) / 100.0

        // Selling straight into a buy order: sales tax only, no order to pay a broker fee on.
        val instantSellMultiplier: Double = 1.0 - salesTaxPct / 100.0
    }

    data class InventoryItem(
        val typeId: Int,
        val typeName: String,
        val remainingQty: Long,
        val avgCostBasis: Double, // per unit, includes buy broker fee
        val totalCostBasis: Double,
        // Purchase date of the oldest remaining FIFO lot — how long the capital in this
        // item has been sitting unsold. Null only for legacy/synthetic results.
        val oldestLotDate: String? = null,
        // When this position last went from zero to held — the start of the current holding
        // cycle. Realized P&L shown against the current stack counts only sells since then, so a
        // bought-sold-rebought item doesn't carry an earlier, closed cycle's profit.
        val cycleStartDate: String? = null,
    ) {
        val daysHeld: Long?
            get() =
                oldestLotDate?.take(10)?.let {
                    runCatching {
                        java.time.temporal.ChronoUnit.DAYS
                            .between(LocalDate.parse(it), LocalDate.now())
                    }.getOrNull()
                }
    }

    // One FIFO buy lot: quantity remaining, per-unit cost (incl. broker fee), purchase date.
    private data class Lot(
        val qty: Int,
        val cost: Double,
        val date: String,
    )

    // Wallet transactions and manual write-offs both consume/create lots and must be applied in
    // one true chronological order — a write-off dated before a later real purchase must not
    // consume that purchase's lot early.
    private sealed class LedgerEvent(
        val date: String,
    ) {
        class Tx(
            val tx: WalletDao.RawTxRecord,
        ) : LedgerEvent(tx.date)

        class WriteOff(
            val adjustment: InventoryAdjustmentDao.Adjustment,
        ) : LedgerEvent(adjustment.date)
    }

    data class RealizedSellTx(
        val date: String,
        val typeId: Int,
        val qty: Int,
        val sellPrice: Double, // gross sell price per unit
        val costBasis: Double, // FIFO cost per unit (includes buy broker fee)
        val profit: Double, // net profit = (sellPrice×sellMult − costBasis) × qty
        val marginPct: Double, // net profit / total cost × 100
        // Quantity-weighted days between buying the matched lots and this sale.
        val heldDays: Double = 0.0,
        // Station/structure the sale happened at (0 for a P2P trade) — the Dashboard's per-station P&L.
        val locationId: Long = 0,
    )

    data class FifoResult(
        val inventory: Map<Int, InventoryItem>,
        val realizedSells: List<RealizedSellTx>, // sorted by date asc
        val taxConfig: TaxConfig,
        // Per-type average relist fee already netted out of realizedSells' profit/margin above —
        // exposed so a caller re-deriving a single order's own P&L (historyPnl) applies the same
        // adjustment instead of subtracting that order's exact relistFeesPaid a second time.
        val sellRelistPerUnit: Map<Int, Double> = emptyMap(),
        // Cost basis of manually written-off lots (see InventoryAdjustmentDao) — removed from
        // inventory but deliberately NOT in realizedSells/totalRealizedPnl, since a write-off has
        // no sale revenue behind it and shouldn't fabricate a profit/loss figure.
        val writtenOffCost: Double = 0.0,
        // Cost basis of every open lot at the end of each day that had a ledger event (yyyy-MM-dd,
        // ascending) -- the stock leg of the dashboard's net-worth history. Days in between hold
        // the previous day's value.
        val stockCostByDay: Map<String, Double> = emptyMap(),
    ) {
        val totalRealizedPnl: Double = realizedSells.sumOf { it.profit }
        val realizedByType: Map<Int, List<RealizedSellTx>> = realizedSells.groupBy { it.typeId }

        // Best available FIFO cost basis for a type: current inventory first,
        // then weighted average from historical realized sells.
        fun avgCostBasisForType(typeId: Int): Double? {
            inventory[typeId]?.avgCostBasis?.let { return it }
            val sells = realizedByType[typeId] ?: return null
            if (sells.isEmpty()) return null
            val totalQty = sells.sumOf { it.qty.toDouble() }
            return if (totalQty > 0) sells.sumOf { it.costBasis * it.qty } / totalQty else null
        }
    }

    // ESI doesn't link a wallet transaction to the order that placed it, so a specific closed
    // order's relist fees can't be pinned to the exact units it filled. Spread each closed order's
    // relist fees evenly across the units it filled, then average per type -- every buy/sell of
    // that type carries a representative share instead of the fee being lost (buy side) or handled
    // ad hoc in just one summary number (sell side, as it used to be). Instant orders are left out:
    // they're never relisted, and their units would only dilute the average.
    private fun relistPerUnitByType(
        history: List<OrderHistoryDao.OrderHistoryRecord>,
        isBuyOrder: Boolean,
    ): Map<Int, Double> =
        history
            .filter { it.isBuyOrder == isBuyOrder && it.duration > 0 }
            .groupBy { it.typeId }
            .mapNotNull { (typeId, orders) ->
                val filled = orders.sumOf { it.volumeTotal - it.volumeRemaining }
                if (filled <= 0) null else typeId to orders.sumOf { it.relistFeesPaid } / filled
            }.toMap()

    // An instant trade (buying from a sell order, selling into a buy order) is an ESI order with
    // duration 0, and it pays no broker fee -- checked against the wallet journal: none of 745 had
    // a brokers_fee entry, while every regular order did. ESI doesn't link it to its transactions,
    // so match on type, side and time: fills land up to ~4 s after `issued` (0-1 s for most; 5 s
    // caught 745 of 746 instant orders on real data, with no regular-order fill mistaken for one).
    // Transactions older than the order history ESI still returns (~90 days) can't be matched and
    // keep the broker fee.
    private const val INSTANT_MATCH_SECONDS = 5L

    private data class TradeKey(
        val typeId: Int,
        val isBuy: Boolean,
        val epochSecond: Long,
    )

    private fun instantTradeKeys(history: List<OrderHistoryDao.OrderHistoryRecord>): Set<TradeKey> =
        history
            .filter { it.duration == 0 }
            .flatMap { o ->
                val at = runCatching { Instant.parse(o.issued).epochSecond }.getOrNull() ?: return@flatMap emptyList()
                (-INSTANT_MATCH_SECONDS..INSTANT_MATCH_SECONDS).map { TradeKey(o.typeId, o.isBuyOrder, at + it) }
            }.toSet()

    // Transaction dates are stored in local time (see WalletDao.insertTransaction).
    private fun WalletDao.RawTxRecord.key(): TradeKey? =
        runCatching { LocalDateTime.parse(date).atZone(ZoneId.systemDefault()).toEpochSecond() }
            .getOrNull()
            ?.let { TradeKey(typeId, isBuy, it) }

    private fun daysBetween(
        from: String,
        to: String,
    ): Long =
        runCatching {
            java.time.temporal.ChronoUnit.DAYS
                .between(LocalDate.parse(from.take(10)), LocalDate.parse(to.take(10)))
        }.getOrDefault(0L)

    fun compute(
        characterId: Int? = null,
        corporationId: Int? = null,
        taxConfig: TaxConfig = TaxConfig(),
    ): FifoResult {
        val transactions = WalletDao.getAllTransactions(characterId, corporationId)
        val adjustments = InventoryAdjustmentDao.getAll(characterId, corporationId)
        val history = OrderHistoryDao.getAll(characterId = characterId, corporationId = corporationId, limit = 100_000)
        val buyRelistPerUnit = relistPerUnitByType(history, isBuyOrder = true)
        val sellRelistPerUnit = relistPerUnitByType(history, isBuyOrder = false)
        val instantKeys = instantTradeKeys(history)

        val lots = mutableMapOf<Int, ArrayDeque<Lot>>()
        val cycleStart = mutableMapOf<Int, String>()
        val typeNames = mutableMapOf<Int, String>()
        val realized = mutableListOf<RealizedSellTx>()
        var writtenOffCost = 0.0
        var openCost = 0.0
        val stockCostByDay = linkedMapOf<String, Double>()

        val events =
            (transactions.map { LedgerEvent.Tx(it) } + adjustments.map { LedgerEvent.WriteOff(it) })
                .sortedBy { it.date }

        for (event in events) {
            when (event) {
                is LedgerEvent.Tx -> {
                    val tx = event.tx
                    typeNames[tx.typeId] = tx.typeName
                    val instant = !tx.isP2p && tx.key() in instantKeys
                    if (tx.isBuy) {
                        // Store adjusted cost: price + broker fee paid to place the buy order, plus this
                        // type's average buy-side relist fee per unit (see relistPerUnitByType). Neither
                        // applies to a P2P trade — it's a direct exchange outside the market, with no
                        // order (and so no broker fee/relists) behind it at all; an instant buy has an
                        // order, but neither (see instantTradeKeys).
                        val adjustedCost =
                            when {
                                tx.isP2p || instant -> tx.unitPrice
                                else -> tx.unitPrice * taxConfig.buyMultiplier + (buyRelistPerUnit[tx.typeId] ?: 0.0)
                            }
                        val queue = lots.getOrPut(tx.typeId) { ArrayDeque() }
                        if (queue.isEmpty()) cycleStart[tx.typeId] = tx.date
                        queue.addLast(Lot(tx.quantity, adjustedCost, tx.date))
                        openCost += tx.quantity * adjustedCost
                    } else {
                        val queue = lots.getOrPut(tx.typeId) { ArrayDeque() }
                        var remaining = tx.quantity
                        var costConsumed = 0.0
                        var qtyMatched = 0
                        var heldDaySum = 0.0

                        while (remaining > 0 && queue.isNotEmpty()) {
                            val lot = queue.removeFirst()
                            val consume = minOf(remaining, lot.qty)
                            costConsumed += consume * lot.cost
                            qtyMatched += consume
                            heldDaySum += consume * daysBetween(lot.date, tx.date)
                            if (consume < lot.qty) queue.addFirst(lot.copy(qty = lot.qty - consume))
                            remaining -= consume
                        }
                        openCost -= costConsumed

                        if (qtyMatched > 0) {
                            val cb = costConsumed / qtyMatched
                            // Net of tax/broker fee (sellMultiplier) and this type's average sell-side
                            // relist fee per unit (see relistPerUnitByType) — again, neither applies to a
                            // P2P disposal, and an instant sell pays only the sales tax.
                            val netSellPrice =
                                when {
                                    tx.isP2p -> tx.unitPrice
                                    instant -> tx.unitPrice * taxConfig.instantSellMultiplier
                                    else -> tx.unitPrice * taxConfig.sellMultiplier - (sellRelistPerUnit[tx.typeId] ?: 0.0)
                                }
                            val profit = qtyMatched * (netSellPrice - cb)
                            val margin = if (cb > 0) (netSellPrice - cb) / cb * 100.0 else 0.0
                            realized.add(
                                RealizedSellTx(
                                    tx.date,
                                    tx.typeId,
                                    qtyMatched,
                                    tx.unitPrice,
                                    cb,
                                    profit,
                                    margin,
                                    heldDaySum / qtyMatched,
                                    tx.locationId,
                                ),
                            )
                        }
                    }
                }

                is LedgerEvent.WriteOff -> {
                    val adj = event.adjustment
                    typeNames[adj.typeId] = adj.typeName
                    val queue = lots.getOrPut(adj.typeId) { ArrayDeque() }
                    var remaining = adj.quantity
                    while (remaining > 0 && queue.isNotEmpty()) {
                        val lot = queue.removeFirst()
                        val consume = minOf(remaining, lot.qty.toLong()).toInt()
                        writtenOffCost += consume * lot.cost
                        openCost -= consume * lot.cost
                        if (consume < lot.qty) queue.addFirst(lot.copy(qty = lot.qty - consume))
                        remaining -= consume
                    }
                }
            }
            stockCostByDay[event.date.take(10)] = openCost
        }

        val inventory =
            lots
                .mapValues { (typeId, queue) ->
                    val qty = queue.sumOf { it.qty.toLong() }
                    val cost = queue.sumOf { it.qty.toDouble() * it.cost }
                    InventoryItem(
                        typeId,
                        typeNames[typeId] ?: "",
                        qty,
                        if (qty > 0) cost / qty else 0.0,
                        cost,
                        oldestLotDate = queue.firstOrNull()?.date,
                        cycleStartDate = cycleStart[typeId],
                    )
                }.filter { it.value.remainingQty > 0 }

        return FifoResult(inventory, realized, taxConfig, sellRelistPerUnit, writtenOffCost, stockCostByDay)
    }

    // One character's or corp's ledger, with its own fee settings.
    data class Scope(
        val characterId: Int?,
        val corporationId: Int?,
        val taxConfig: TaxConfig,
    )

    // Combined view of several characters/corps: FIFO runs per scope and the results are merged.
    // compute(null, null) pools every ledger into one queue instead, so one character's sell can
    // consume another character's lot (and everyone gets one character's fees).
    fun computeCombined(
        scopes: List<Scope>,
        taxConfig: TaxConfig,
    ): FifoResult = merge(scopes.map { compute(it.characterId, it.corporationId, it.taxConfig) }, taxConfig)

    // [taxConfig] is only the merged result's display config (valuing stock at a sell price); each
    // part's figures were already computed with its own.
    internal fun merge(
        parts: List<FifoResult>,
        taxConfig: TaxConfig,
    ): FifoResult {
        val inventory =
            parts
                .flatMap { it.inventory.values }
                .groupBy { it.typeId }
                .mapValues { (_, items) ->
                    val qty = items.sumOf { it.remainingQty }
                    val cost = items.sumOf { it.totalCostBasis }
                    items.first().copy(
                        remainingQty = qty,
                        avgCostBasis = if (qty > 0) cost / qty else 0.0,
                        totalCostBasis = cost,
                        oldestLotDate = items.mapNotNull { it.oldestLotDate }.minOrNull(),
                        cycleStartDate = items.mapNotNull { it.cycleStartDate }.minOrNull(),
                    )
                }
        // Each part's map is sparse (only days with an event, carrying forward in between), so sum
        // every part's carried-forward value on the union of their days.
        val stockCostByDay = linkedMapOf<String, Double>()
        val last = DoubleArray(parts.size)
        for (day in parts.flatMap { it.stockCostByDay.keys }.toSortedSet()) {
            parts.forEachIndexed { i, p -> p.stockCostByDay[day]?.let { last[i] = it } }
            stockCostByDay[day] = last.sum()
        }
        return FifoResult(
            inventory = inventory,
            realizedSells = parts.flatMap { it.realizedSells }.sortedBy { it.date },
            taxConfig = taxConfig,
            // ponytail: per-type relist averages from different ledgers don't combine exactly; last
            // one wins. Only an order's own historyPnl reads it, and that's never a combined view.
            sellRelistPerUnit = parts.fold(emptyMap()) { acc, p -> acc + p.sellRelistPerUnit },
            writtenOffCost = parts.sumOf { it.writtenOffCost },
            stockCostByDay = stockCostByDay,
        )
    }

    // Returns realized profit and cost-weighted margin % for a specific fulfilled sell order,
    // using date+qty matching against the type's real realized sells (not the order's own listed
    // price, which is just its last ESI snapshot and can be stale after manual re-pricing).
    // `issuedDate` comes from ActiveOrderDao/OrderHistoryDao, stored as the raw UTC timestamp ESI
    // sent (its offset is needed elsewhere for exact expiry/duration math). `result`'s sell dates
    // come from WalletDao, which converts to local time at ingestion -- so this comparison must
    // convert issuedDate the same way, or the two sides silently drift apart by the UTC offset.
    fun pnlForOrder(
        result: FifoResult,
        typeId: Int,
        issuedDate: String,
        filledQty: Int,
    ): Pair<Double, Double>? {
        if (filledQty <= 0) return null
        val localIssuedDate = issuedDate.utcToLocalDateTime()
        // ESI resets `issued` on every price modify, so a repriced order's earlier fills sit before
        // it. Take sells from `issued` forward first, then walk back from `issued` for the rest.
        val (before, after) = result.realizedByType[typeId]?.partition { it.date < localIssuedDate } ?: return null
        val sells = after + before.asReversed()

        var remaining = filledQty
        var totalProfit = 0.0
        var totalCost = 0.0

        for (sell in sells) {
            if (remaining <= 0) break
            val take = minOf(remaining, sell.qty)
            totalProfit += sell.profit * (take.toDouble() / sell.qty)
            totalCost += sell.costBasis * take
            remaining -= take
        }

        if (remaining == filledQty) return null
        val margin = if (totalCost > 0) totalProfit / totalCost * 100 else 0.0
        return totalProfit to margin
    }
}

// FIFO cost-basis P&L rolled up by calendar window, mirroring PnlWindow's cash-flow
// rollups so Dashboard/Wallet can show both figures side by side.
data class RealizedPnlWindow(
    val todayPnl: Double,
    val pnl7d: Double,
    val pnl30d: Double,
    // Trailing 365 days, not calendar year — same "rolling window from today" convention as
    // pnl7d/pnl30d, not a Jan-1 reset (used by the Nostr trader leaderboard, issue #17).
    val pnl365d: Double,
    val pnlAll: Double,
)

fun CostBasisService.FifoResult.realizedPnlWindow(referenceDate: LocalDate = LocalDate.now()): RealizedPnlWindow {
    val today = referenceDate.toString()
    // N days including today, the same window as the Wallet period switch's "7d"/"30d".
    val week7Start = referenceDate.minusDays(6).toString()
    val month30Start = referenceDate.minusDays(29).toString()
    val year365Start = referenceDate.minusDays(364).toString()

    fun dayOf(sell: CostBasisService.RealizedSellTx) = sell.date.substring(0, 10)
    return RealizedPnlWindow(
        todayPnl = realizedSells.filter { dayOf(it) == today }.sumOf { it.profit },
        pnl7d = realizedSells.filter { dayOf(it) >= week7Start }.sumOf { it.profit },
        pnl30d = realizedSells.filter { dayOf(it) >= month30Start }.sumOf { it.profit },
        pnl365d = realizedSells.filter { dayOf(it) >= year365Start }.sumOf { it.profit },
        pnlAll = totalRealizedPnl,
    )
}
