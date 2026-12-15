package org.eventt.features.orders

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eventt.core.database.InventoryAdjustmentDao
import org.eventt.core.database.OrderHistoryDao
import org.eventt.core.model.stringBlocking
import org.eventt.core.model.utcToLocalDateTime
import org.eventt.orders.generated.resources.*
import org.eventt.ui.common.ensureVisible
import org.eventt.ui.common.formatIsk
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import java.time.Instant

// ── Sorting ───────────────────────────────────────────────────────────────

// Buy-only: sorts by a value derived from market comparison, which doesn't live on CharacterOrder
// itself -- computed once per row in computeBuyMetrics, sorted here.
private fun sortBuyMetrics(
    list: List<BuyOrderMetrics>,
    col: SortCol,
    dir: SortDir,
): List<BuyOrderMetrics> {
    val sorted =
        when (col) {
            SortCol.NAME -> list.sortedBy { it.order.typeName }

            SortCol.PRICE -> list.sortedBy { it.order.price }

            SortCol.DISTANCE -> list.sortedBy { it.distancePct ?: Double.NEGATIVE_INFINITY }

            SortCol.RELIST -> list.sortedBy { it.order.relistFeesPaid }

            SortCol.MARGIN -> list.sortedBy { it.marginPct ?: Double.NEGATIVE_INFINITY }

            SortCol.BEST_MARGIN -> list.sortedBy { it.bestMarginPct ?: Double.NEGATIVE_INFINITY }

            SortCol.VOLUME -> list.sortedBy { it.order.volumeRemaining }

            SortCol.TOTAL -> list.sortedBy { it.order.total }

            SortCol.TIME_LEFT -> list.sortedBy { it.order.timeLeftSeconds }

            SortCol.ORDER_AGE -> list.sortedBy { it.order.orderAgeSeconds }

            // Ascending = most contested first (least time on top); no data sorts last.
            SortCol.COMPETITION -> list.sortedBy { it.competition?.timeOnTopPct ?: 2.0 }

            SortCol.COST, SortCol.PROFIT -> list // Sell-only columns, not shown here
        }
    return if (dir == SortDir.DESC) sorted.reversed() else sorted
}

// Sell-only: sorts by a value derived from cost basis / market comparison, neither of which lives
// on CharacterOrder itself -- computed once per row in computeSellMetrics, sorted here.
private fun sortSellMetrics(
    list: List<SellOrderMetrics>,
    col: SortCol,
    dir: SortDir,
): List<SellOrderMetrics> {
    val sorted =
        when (col) {
            SortCol.NAME -> list.sortedBy { it.order.typeName }

            SortCol.COST -> list.sortedBy { it.costBasis ?: Double.NEGATIVE_INFINITY }

            SortCol.PRICE -> list.sortedBy { it.order.price }

            SortCol.DISTANCE -> list.sortedBy { it.distancePct ?: Double.NEGATIVE_INFINITY }

            SortCol.RELIST -> list.sortedBy { it.order.relistFeesPaid }

            SortCol.PROFIT -> list.sortedBy { it.totalProfit ?: Double.NEGATIVE_INFINITY }

            SortCol.MARGIN -> list.sortedBy { it.marginPct ?: Double.NEGATIVE_INFINITY }

            SortCol.BEST_MARGIN -> list.sortedBy { it.bestMarginPct ?: Double.NEGATIVE_INFINITY }

            SortCol.VOLUME -> list.sortedBy { it.order.volumeRemaining }

            SortCol.TOTAL -> list.sortedBy { it.order.total }

            SortCol.TIME_LEFT -> list.sortedBy { it.order.timeLeftSeconds }

            // Ascending = most contested first (least time on top); no data sorts last.
            SortCol.COMPETITION -> list.sortedBy { it.competition?.timeOnTopPct ?: 2.0 }

            SortCol.ORDER_AGE -> list // Buy-only column, not shown here
        }
    return if (dir == SortDir.DESC) sorted.reversed() else sorted
}

// ── Tables ────────────────────────────────────────────────────────────────

// Every per-row derived value the Sell table shows or sorts by, computed once so sorting doesn't
// have to re-derive it and rows don't duplicate the math.
internal data class SellOrderMetrics(
    val order: CharacterOrder,
    val comparison: MarketComparison?,
    val costBasis: Double?,
    val isEstimated: Boolean,
    val totalProfit: Double?,
    val marginPct: Double?,
    val bestMarginPct: Double?,
    val updatesRemaining: Int?,
    // Beaten: another sell order at the same station is currently cheaper than ours.
    val isBeaten: Boolean,
    val competition: CompetitionService.Stats?,
    val distancePct: Double? = null,
    // Flagged long-term by hand (see StandingOrders): never beaten.
    val isStanding: Boolean = false,
)

internal fun computeSellMetrics(
    order: CharacterOrder,
    inventory: Map<Int, CostBasisService.InventoryItem>,
    historyCostBasis: Map<Int, Double>,
    taxConfig: CostBasisService.TaxConfig,
    comparisons: Map<Pair<Int, Long>, MarketComparison>,
    competition: Map<Triple<Int, Long, Boolean>, CompetitionService.Stats>,
    relistDiscountPct: Double,
): SellOrderMetrics {
    val comparison = comparisons[order.typeId to order.locationId]
    val costBasis = inventory[order.typeId]?.avgCostBasis ?: historyCostBasis[order.typeId]
    val isEstimated = inventory[order.typeId] == null && costBasis != null
    val netSellPrice = order.price * taxConfig.sellMultiplier
    // Whole remaining position, not per-unit: profit/margin should reflect what this order
    // actually nets after the relist fees already sunk into it, not just its current listed price.
    // Only the remaining units' share of the relist fees: on a mostly-filled order the full sum
    // was paid across volumes long since sold, and charging it all to the tail reads as a loss.
    val sunkFees = if (order.volumeTotal > 0) order.relistFeesPaid * order.volumeRemaining / order.volumeTotal else 0.0
    val totalProfit = costBasis?.let { order.volumeRemaining * (netSellPrice - it) - sunkFees }
    val marginPct =
        costBasis?.let { cb ->
            totalProfit?.let { p -> if (cb > 0 && order.volumeRemaining > 0) p / (cb * order.volumeRemaining) * 100 else null }
        }
    // "If I matched the top competing sell price instead" against my own cost basis -- not the
    // region market-flip metric BuyOrderRow uses, since a sell order already owns the item.
    // Matching that price means relisting this order, which charges another modification fee on
    // top of whatever relist fees are already sunk into it -- net out both, the same way
    // totalProfit does, or "Best Margin" would overstate what relisting to the front actually nets.
    val bestMarginPct =
        comparison?.bestSell?.let { bestSell ->
            costBasis?.let { cb ->
                if (cb > 0 && order.volumeRemaining > 0) {
                    val modFee =
                        OrderFeeService.computeModificationFee(
                            oldPrice = order.price,
                            newPrice = bestSell,
                            volumeRemaining = order.volumeRemaining,
                            brokerFeePct = taxConfig.brokerFeePct,
                            relistDiscountPct = relistDiscountPct,
                        )
                    val bestProfit =
                        order.volumeRemaining * (bestSell * taxConfig.sellMultiplier - cb) - sunkFees - modFee
                    bestProfit / (cb * order.volumeRemaining) * 100
                } else {
                    null
                }
            }
        }
    val updatesRemaining =
        OrderFeeService.estimateUpdatesRemaining(
            volumeRemaining = order.volumeRemaining,
            price = order.price,
            netSellPricePerUnit = netSellPrice,
            costBasis = costBasis,
            brokerFeePct = taxConfig.brokerFeePct,
            relistCount = order.relistCount,
            relistFeesPaid = sunkFees,
            relistDiscountPct = relistDiscountPct,
        )
    val isStanding = StandingOrders.isManual(order.orderId)
    val isBeaten = comparison?.bestSell != null && comparison.bestSell < order.price && !isStanding
    val competitionStats = competition[Triple(order.typeId, order.locationId, false)]
    return SellOrderMetrics(
        order,
        comparison,
        costBasis,
        isEstimated,
        totalProfit,
        marginPct,
        bestMarginPct,
        updatesRemaining,
        isBeaten,
        competitionStats,
        distancePct(order.price, isBuy = false, comparison),
        isStanding,
    )
}

@Composable
internal fun SellOrdersTable(
    orders: List<CharacterOrder>,
    sortCol: SortCol,
    sortDir: SortDir,
    onSort: (SortCol) -> Unit,
    inventory: Map<Int, CostBasisService.InventoryItem>,
    taxConfig: CostBasisService.TaxConfig,
    historyCostBasis: Map<Int, Double>,
    comparisons: Map<Pair<Int, Long>, MarketComparison>,
    competition: Map<Triple<Int, Long, Boolean>, CompetitionService.Stats>,
    relistDiscountPct: Double,
    showBeatenOnly: Boolean,
    selectedOrderId: Long?,
    activeOrderId: Long?,
    onSelect: (Long) -> Unit,
    onAction: (CharacterOrder) -> Unit,
    standingFilter: StandingFilter = StandingFilter.ALL,
) {
    val longTerm by StandingOrders.manual.collectAsState()
    val metrics =
        remember(
            longTerm,
            orders,
            inventory,
            historyCostBasis,
            taxConfig,
            comparisons,
            competition,
            relistDiscountPct,
        ) {
            orders.map {
                computeSellMetrics(
                    it,
                    inventory,
                    historyCostBasis,
                    taxConfig,
                    comparisons,
                    competition,
                    relistDiscountPct,
                )
            }
        }
    val visible = metrics.filter { (!showBeatenOnly || it.isBeaten) && standingFilter.accepts(it.isStanding) }
    val sorted = sortSellMetrics(visible, sortCol, sortDir)

    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SortHeader(stringResource(Res.string.h_name), SortCol.NAME, sortCol, sortDir, onSort, Modifier.weight(4f))
            SortHeader(
                stringResource(Res.string.h_cost),
                SortCol.COST,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.8f),
                tooltip = stringResource(Res.string.tip_o_cost),
            )
            SortHeader(
                stringResource(Res.string.h_price_best),
                SortCol.PRICE,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(2.4f),
                tooltip = stringResource(Res.string.tip_o_price_sell),
            )
            SortHeader(
                stringResource(Res.string.h_distance),
                SortCol.DISTANCE,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.1f),
                tooltip = stringResource(Res.string.tip_o_distance_sell),
            )
            SortHeader(
                stringResource(Res.string.h_relist),
                SortCol.RELIST,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.8f),
                tooltip = stringResource(Res.string.tip_o_relist),
            )
            SortHeader(
                stringResource(Res.string.h_profit),
                SortCol.PROFIT,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.8f),
                tooltip = stringResource(Res.string.tip_o_profit),
            )
            SortHeader(
                stringResource(Res.string.h_margin),
                SortCol.MARGIN,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.2f),
                tooltip = stringResource(Res.string.tip_o_margin_sell),
            )
            SortHeader(
                stringResource(Res.string.h_best_margin),
                SortCol.BEST_MARGIN,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.4f),
                tooltip = stringResource(Res.string.tip_o_best_margin_sell),
            )
            SortHeader(
                stringResource(Res.string.h_volume),
                SortCol.VOLUME,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(2.1f),
                tooltip = stringResource(Res.string.tip_o_volume),
            )
            SortHeader(
                stringResource(Res.string.h_total),
                SortCol.TOTAL,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_o_total),
            )
            SortHeader(
                stringResource(Res.string.h_competition),
                SortCol.COMPETITION,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.8f),
                tooltip = stringResource(Res.string.tip_o_competition),
            )
            SortHeader(
                stringResource(Res.string.h_time_left),
                SortCol.TIME_LEFT,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.5f),
                tooltip = stringResource(Res.string.tip_o_time_left),
            )
            StaticHeader("", Modifier.width(48.dp))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        val listState = rememberLazyListState()
        // The hotkey cycles activeOrderId through the list, but the highlighted row moves
        // independently of scroll position — without this, cycling can walk the active row
        // off-screen with no visual indication of where it went.
        LaunchedEffect(activeOrderId, sorted) {
            val idx = sorted.indexOfFirst { it.order.orderId == activeOrderId }
            if (idx >= 0) listState.ensureVisible(idx)
        }
        val pick = remember { RowPick() }
        pick.visible = remember(sorted) { sorted.map { it.order.orderId } }
        LazyColumn(state = listState, modifier = Modifier.dragPick(pick, listState)) {
            items(sorted, key = { it.order.orderId }) { m ->
                SellOrderRow(
                    metrics = m,
                    isSelected = selectedOrderId == m.order.orderId,
                    isActiveInGame = activeOrderId == m.order.orderId,
                    onSelect = { onSelect(m.order.orderId) },
                    onAction = { onAction(m.order) },
                    pick = pick,
                )
                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            }
        }
    }
}

// Every per-row derived value the Buy table shows or sorts by, computed once so sorting doesn't
// have to re-derive it and rows don't duplicate the math.
internal data class BuyOrderMetrics(
    val order: CharacterOrder,
    val comparison: MarketComparison?,
    val marginPct: Double?,
    val bestMarginPct: Double?,
    // Overbid: another buy order region-wide currently pays more than ours — and ours isn't a
    // standing order deliberately sitting far under it (see StandingOrders).
    val isOverbid: Boolean,
    val competition: CompetitionService.Stats?,
    val distancePct: Double? = null,
    val isStanding: Boolean = false,
)

internal fun computeBuyMetrics(
    order: CharacterOrder,
    taxConfig: CostBasisService.TaxConfig,
    comparisons: Map<Pair<Int, Long>, MarketComparison>,
    competition: Map<Triple<Int, Long, Boolean>, CompetitionService.Stats>,
    marginRange: Int = MarginRange.STATION,
): BuyOrderMetrics {
    val comparison = comparisons[order.typeId to order.locationId]
    // Margin if this order fills and the item is resold at the current best sell price — at this
    // station, or anywhere within [marginRange] jumps of it.
    val resale =
        if (marginRange == MarginRange.STATION) {
            comparison?.bestSell
        } else {
            comparison?.regionSells?.filter { it.second <= marginRange }?.minOfOrNull { it.first }
        }
    val marginPct = computeMarginPct(order.price, resale, taxConfig)
    val bestMarginPct = computeBestMarginPct(comparison, taxConfig, resale)
    val isStanding = StandingOrders.isManual(order.orderId) || StandingOrders.isStanding(order.price, comparison?.bestBuy)
    val isOverbid = comparison?.bestBuy != null && comparison.bestBuy > order.price && !isStanding
    // Buy competition is per station too (buys reaching it), matching recordTopSnapshots.
    val competitionStats = competition[Triple(order.typeId, order.locationId, true)]
    return BuyOrderMetrics(
        order,
        comparison,
        marginPct,
        bestMarginPct,
        isOverbid,
        competitionStats,
        distancePct(order.price, isBuy = true, comparison),
        isStanding,
    )
}

@Composable
internal fun BuyOrdersTable(
    orders: List<CharacterOrder>,
    sortCol: SortCol,
    sortDir: SortDir,
    onSort: (SortCol) -> Unit,
    taxConfig: CostBasisService.TaxConfig,
    comparisons: Map<Pair<Int, Long>, MarketComparison>,
    competition: Map<Triple<Int, Long, Boolean>, CompetitionService.Stats>,
    showOverbidOnly: Boolean,
    // Not read here — keys the metrics so a threshold change re-derives isStanding/isOverbid.
    standingPct: Double,
    selectedOrderId: Long?,
    activeOrderId: Long?,
    onSelect: (Long) -> Unit,
    onAction: (CharacterOrder) -> Unit,
    marginRange: Int = MarginRange.STATION,
    standingFilter: StandingFilter = StandingFilter.ALL,
) {
    val longTerm by StandingOrders.manual.collectAsState()
    val metrics =
        remember(longTerm, orders, taxConfig, comparisons, competition, standingPct, marginRange) {
            orders.map { computeBuyMetrics(it, taxConfig, comparisons, competition, marginRange) }
        }
    val visible = metrics.filter { (!showOverbidOnly || it.isOverbid) && standingFilter.accepts(it.isStanding) }
    val sorted = sortBuyMetrics(visible, sortCol, sortDir)

    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SortHeader(stringResource(Res.string.h_name), SortCol.NAME, sortCol, sortDir, onSort, Modifier.weight(4f))
            SortHeader(
                stringResource(Res.string.h_price_best),
                SortCol.PRICE,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(2.4f),
                tooltip = stringResource(Res.string.tip_o_price_buy),
            )
            SortHeader(
                stringResource(Res.string.h_distance),
                SortCol.DISTANCE,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.1f),
                tooltip = stringResource(Res.string.tip_o_distance_buy),
            )
            SortHeader(
                stringResource(Res.string.h_relist),
                SortCol.RELIST,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.6f),
                tooltip = stringResource(Res.string.tip_o_relist_buy),
            )
            SortHeader(
                stringResource(Res.string.h_margin),
                SortCol.MARGIN,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.2f),
                tooltip = stringResource(Res.string.tip_o_margin_buy),
            )
            SortHeader(
                stringResource(Res.string.h_best_margin),
                SortCol.BEST_MARGIN,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.4f),
                tooltip = stringResource(Res.string.tip_o_best_margin_buy),
            )
            SortHeader(
                stringResource(Res.string.h_volume),
                SortCol.VOLUME,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(2.1f),
                tooltip = stringResource(Res.string.tip_o_volume),
            )
            SortHeader(
                stringResource(Res.string.h_total),
                SortCol.TOTAL,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_o_total),
            )
            SortHeader(
                stringResource(Res.string.h_competition),
                SortCol.COMPETITION,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.8f),
                tooltip = stringResource(Res.string.tip_o_competition),
            )
            SortHeader(
                stringResource(Res.string.h_time_left),
                SortCol.TIME_LEFT,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.5f),
                tooltip = stringResource(Res.string.tip_o_time_left),
            )
            SortHeader(
                stringResource(Res.string.h_order_age),
                SortCol.ORDER_AGE,
                sortCol,
                sortDir,
                onSort,
                Modifier.weight(1.5f),
                tooltip = stringResource(Res.string.tip_o_age),
            )
            StaticHeader("", Modifier.width(48.dp))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        val listState = rememberLazyListState()
        // The hotkey cycles activeOrderId through the list, but the highlighted row moves
        // independently of scroll position — without this, cycling can walk the active row
        // off-screen with no visual indication of where it went.
        LaunchedEffect(activeOrderId, sorted) {
            val idx = sorted.indexOfFirst { it.order.orderId == activeOrderId }
            if (idx >= 0) listState.ensureVisible(idx)
        }
        val pick = remember { RowPick() }
        pick.visible = remember(sorted) { sorted.map { it.order.orderId } }
        LazyColumn(state = listState, modifier = Modifier.dragPick(pick, listState)) {
            items(sorted, key = { it.order.orderId }) { m ->
                BuyOrderRow(
                    metrics = m,
                    isSelected = selectedOrderId == m.order.orderId,
                    isActiveInGame = activeOrderId == m.order.orderId,
                    onSelect = { onSelect(m.order.orderId) },
                    onAction = { onAction(m.order) },
                    pick = pick,
                )
                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            }
        }
    }
}

internal enum class HistorySortCol { NAME, TYPE, STATE, PRICE, PROFIT, MARGIN, VOLUME, ISSUED, STATION }

// Profit/margin aren't stored on OrderHistoryRecord (historyPnl derives them from the FIFO
// result), so they're computed once here rather than re-derived by both the sort and each row.
internal data class HistoryRowMetrics(
    val order: OrderHistoryDao.OrderHistoryRecord,
    val pnl: Double?,
    val marginPct: Double?,
)

private fun sortHistoryMetrics(
    list: List<HistoryRowMetrics>,
    col: HistorySortCol,
    dir: SortDir,
): List<HistoryRowMetrics> {
    val sorted =
        when (col) {
            HistorySortCol.NAME -> list.sortedBy { it.order.typeName }
            HistorySortCol.TYPE -> list.sortedBy { it.order.isBuyOrder }
            HistorySortCol.STATE -> list.sortedBy { effectiveOrderState(it.order) }
            HistorySortCol.PRICE -> list.sortedBy { it.order.price }
            HistorySortCol.PROFIT -> list.sortedBy { it.pnl ?: Double.NEGATIVE_INFINITY }
            HistorySortCol.MARGIN -> list.sortedBy { it.marginPct ?: Double.NEGATIVE_INFINITY }
            HistorySortCol.VOLUME -> list.sortedBy { it.order.volumeTotal }
            HistorySortCol.ISSUED -> list.sortedBy { it.order.issued }
            HistorySortCol.STATION -> list.sortedBy { it.order.stationName }
        }
    return if (dir == SortDir.DESC) sorted.reversed() else sorted
}

@Composable
internal fun OrderHistoryTable(
    orders: List<OrderHistoryDao.OrderHistoryRecord>,
    fifoResult: CostBasisService.FifoResult?,
) {
    var sortCol by remember { mutableStateOf(HistorySortCol.ISSUED) }
    var sortDir by remember { mutableStateOf(SortDir.DESC) }

    fun toggleSort(col: HistorySortCol) {
        if (sortCol == col) {
            sortDir = if (sortDir == SortDir.ASC) SortDir.DESC else SortDir.ASC
        } else {
            sortCol = col
            sortDir = SortDir.DESC
        }
    }

    val metrics =
        remember(orders, fifoResult) {
            orders.map { order ->
                val (pnl, margin) = historyPnl(order, fifoResult)
                HistoryRowMetrics(order, pnl, margin)
            }
        }
    val sorted = sortHistoryMetrics(metrics, sortCol, sortDir)

    Column {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SortHeader(stringResource(Res.string.h_name), HistorySortCol.NAME, sortCol, sortDir, ::toggleSort, Modifier.weight(3f))
            SortHeader(stringResource(Res.string.h_type), HistorySortCol.TYPE, sortCol, sortDir, ::toggleSort, Modifier.weight(1f))
            SortHeader(
                stringResource(Res.string.h_state),
                HistorySortCol.STATE,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(1.5f),
                tooltip = stringResource(Res.string.tip_h_state),
            )
            SortHeader(stringResource(Res.string.h_price), HistorySortCol.PRICE, sortCol, sortDir, ::toggleSort, Modifier.weight(2f))
            SortHeader(
                stringResource(Res.string.h_profit),
                HistorySortCol.PROFIT,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_h_profit),
            )
            SortHeader(
                stringResource(Res.string.h_margin),
                HistorySortCol.MARGIN,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(1.2f),
                tooltip = stringResource(Res.string.tip_h_margin),
            )
            SortHeader(
                stringResource(Res.string.h_volume),
                HistorySortCol.VOLUME,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_h_volume),
            )
            SortHeader(stringResource(Res.string.h_issued), HistorySortCol.ISSUED, sortCol, sortDir, ::toggleSort, Modifier.weight(2f))
            SortHeader(stringResource(Res.string.h_station), HistorySortCol.STATION, sortCol, sortDir, ::toggleSort, Modifier.weight(2.5f))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        LazyColumn {
            items(sorted, key = { it.order.orderId }) { m ->
                OrderHistoryRow(m.order, m.pnl, m.marginPct)
                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            }
        }
    }
}

internal enum class InventorySortCol { NAME, QTY, AGE, AVG_COST, TOTAL_COST, SELL_PRICE, PROFIT, MARGIN, REALIZED_PNL }

// Sell price/profit/margin/realized P&L all depend on the active sell order + FIFO lookups below,
// computed once here rather than re-derived by both the sort and each row.
private data class InventoryRowMetrics(
    val item: CostBasisService.InventoryItem,
    val sellPrice: Double?,
    val isOwnListing: Boolean,
    val profitPerUnit: Double?,
    val marginPct: Double?,
    val realizedPnl: Double?,
)

private fun sortInventoryMetrics(
    list: List<InventoryRowMetrics>,
    col: InventorySortCol,
    dir: SortDir,
): List<InventoryRowMetrics> {
    val sorted =
        when (col) {
            InventorySortCol.NAME -> list.sortedBy { it.item.typeName }
            InventorySortCol.QTY -> list.sortedBy { it.item.remainingQty }
            InventorySortCol.AGE -> list.sortedBy { it.item.daysHeld ?: -1 }
            InventorySortCol.AVG_COST -> list.sortedBy { it.item.avgCostBasis }
            InventorySortCol.TOTAL_COST -> list.sortedBy { it.item.totalCostBasis }
            InventorySortCol.SELL_PRICE -> list.sortedBy { it.sellPrice ?: Double.NEGATIVE_INFINITY }
            InventorySortCol.PROFIT -> list.sortedBy { m -> m.profitPerUnit?.let { it * m.item.remainingQty } ?: Double.NEGATIVE_INFINITY }
            InventorySortCol.MARGIN -> list.sortedBy { it.marginPct ?: Double.NEGATIVE_INFINITY }
            InventorySortCol.REALIZED_PNL -> list.sortedBy { it.realizedPnl ?: Double.NEGATIVE_INFINITY }
        }
    return if (dir == SortDir.DESC) sorted.reversed() else sorted
}

@Composable
internal fun InventoryTable(
    inventory: Map<Int, CostBasisService.InventoryItem>,
    sellOrders: List<CharacterOrder>,
    fifoResult: CostBasisService.FifoResult?,
    marketPrices: Map<Int, Double>,
    characterId: Int?,
    corporationId: Int?,
    actingCharId: Int?,
    onAdjusted: () -> Unit,
) {
    var sortCol by remember { mutableStateOf(InventorySortCol.NAME) }
    var sortDir by remember { mutableStateOf(SortDir.ASC) }
    var writeOffTarget by remember { mutableStateOf<CostBasisService.InventoryItem?>(null) }
    var writeOffDefaultQty by remember { mutableStateOf(0L) }
    var showHistory by remember { mutableStateOf(false) }
    var showReconcile by remember { mutableStateOf(false) }
    var showAddPurchase by remember { mutableStateOf(false) }
    var convertTarget by remember { mutableStateOf<Triple<CostBasisService.InventoryItem, Long, String>?>(null) }
    val scope = rememberCoroutineScope()

    fun toggleSort(col: InventorySortCol) {
        if (sortCol == col) {
            sortDir = if (sortDir == SortDir.ASC) SortDir.DESC else SortDir.ASC
        } else {
            sortCol = col
            sortDir = SortDir.DESC
        }
    }

    val sellByType = sellOrders.filter { !it.isBuyOrder && it.state == "active" }.groupBy { it.typeId }
    val realizedByType = fifoResult?.realizedByType ?: emptyMap()
    val tax = fifoResult?.taxConfig ?: CostBasisService.TaxConfig()

    val metrics =
        remember(inventory, sellByType, realizedByType, marketPrices, tax) {
            inventory.values.map { item ->
                val activeOrder = sellByType[item.typeId]?.maxByOrNull { it.price }
                // Current holding cycle only — see InventoryItem.cycleStartDate. Earlier closed
                // cycles' profit lives in History, not against the stack being held now.
                val realized =
                    realizedByType[item.typeId]
                        ?.filter { sell -> item.cycleStartDate == null || sell.date >= item.cycleStartDate }
                        ?.takeIf { it.isNotEmpty() }
                        ?.sumOf { it.profit }
                val sellPrice = activeOrder?.price ?: marketPrices[item.typeId]
                val netSellPrice = sellPrice?.let { it * tax.sellMultiplier }
                val profitPerUnit = netSellPrice?.let { it - item.avgCostBasis }
                val marginPct = profitPerUnit?.let { if (item.avgCostBasis > 0) it / item.avgCostBasis * 100 else null }
                InventoryRowMetrics(item, sellPrice, activeOrder != null, profitPerUnit, marginPct, realized)
            }
        }
    val sorted = sortInventoryMetrics(metrics, sortCol, sortDir)

    fun writeOff(
        item: CostBasisService.InventoryItem,
        quantity: Long,
        reason: String,
    ) {
        scope.launch(Dispatchers.IO) {
            InventoryAdjustmentDao.insert(
                typeId = item.typeId,
                typeName = item.typeName,
                quantity = quantity,
                date = Instant.now().toString().utcToLocalDateTime(),
                reason = reason,
                characterId = characterId,
                corporationId = corporationId,
            )
            withContext(Dispatchers.Main) { onAdjusted() }
        }
    }

    Column {
        val writtenOff = fifoResult?.writtenOffCost ?: 0.0
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                if (writtenOff > 0) stringResource(Res.string.written_off, formatIsk(writtenOff)) else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row {
                TextButton(
                    // Combined view has no single owner to book the purchase against.
                    enabled = characterId != null || corporationId != null,
                    onClick = { showAddPurchase = true },
                ) { Text(stringResource(Res.string.add_purchase)) }
                TextButton(
                    enabled = actingCharId != null,
                    onClick = { showReconcile = true },
                ) { Text(stringResource(Res.string.check_assets)) }
                TextButton(onClick = { showHistory = true }) { Text(stringResource(Res.string.write_off_history)) }
            }
        }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SortHeader(stringResource(Res.string.h_name), InventorySortCol.NAME, sortCol, sortDir, ::toggleSort, Modifier.weight(3f))
            SortHeader(
                stringResource(Res.string.h_qty),
                InventorySortCol.QTY,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(1.5f),
                tooltip = stringResource(Res.string.tip_i_qty),
            )
            SortHeader(
                stringResource(Res.string.h_age),
                InventorySortCol.AGE,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(1f),
                tooltip = stringResource(Res.string.tip_i_age),
            )
            SortHeader(
                stringResource(Res.string.h_avg_cost),
                InventorySortCol.AVG_COST,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_i_avg_cost),
            )
            SortHeader(
                stringResource(Res.string.h_total_cost),
                InventorySortCol.TOTAL_COST,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_i_total_cost),
            )
            SortHeader(
                stringResource(Res.string.h_sell_price),
                InventorySortCol.SELL_PRICE,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_i_sell_price),
            )
            SortHeader(
                stringResource(Res.string.h_total_profit),
                InventorySortCol.PROFIT,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_i_total_profit),
            )
            SortHeader(
                stringResource(Res.string.h_margin),
                InventorySortCol.MARGIN,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(1.2f),
                tooltip = stringResource(Res.string.tip_i_margin),
            )
            SortHeader(
                stringResource(Res.string.h_realized_pnl),
                InventorySortCol.REALIZED_PNL,
                sortCol,
                sortDir,
                ::toggleSort,
                Modifier.weight(2f),
                tooltip = stringResource(Res.string.tip_i_realized),
            )
            Spacer(Modifier.width(28.dp))
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        LazyColumn {
            items(sorted, key = { it.item.typeId }) { m ->
                InventoryRow(
                    m.item,
                    m.sellPrice,
                    m.isOwnListing,
                    m.realizedPnl,
                    tax,
                    onWriteOff = {
                        writeOffTarget = m.item
                        writeOffDefaultQty = m.item.remainingQty
                    },
                )
                HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f))
            }
        }
    }

    writeOffTarget?.let { item ->
        WriteOffDialog(
            item = item,
            defaultQuantity = writeOffDefaultQty,
            onDismiss = { writeOffTarget = null },
            onConfirm = { qty, reason ->
                writeOff(item, qty, reason)
                writeOffTarget = null
            },
            onConvert = { qty, reason ->
                convertTarget = Triple(item, qty, reason)
                writeOffTarget = null
            },
        )
    }

    convertTarget?.let { (item, qty, reason) ->
        ManualPurchaseDialog(
            characterId,
            corporationId,
            onDismiss = { convertTarget = null },
            onChanged = onAdjusted,
            convertFrom = item,
            convertQty = qty,
            convertReason = reason,
        )
    }

    if (showHistory) {
        WriteOffHistoryDialog(
            characterId = characterId,
            corporationId = corporationId,
            onDismiss = { showHistory = false },
            onUndone = onAdjusted,
        )
    }

    if (showAddPurchase) {
        ManualPurchaseDialog(characterId, corporationId, onDismiss = { showAddPurchase = false }, onChanged = onAdjusted)
    }

    if (showReconcile) {
        val acting = actingCharId
        if (acting != null) {
            ReconcileDialog(
                inventory = inventory,
                sellOrders = sellOrders,
                characterId = characterId,
                corporationId = corporationId,
                actingCharId = acting,
                onDismiss = { showReconcile = false },
                onWriteOff = { item, shortfall ->
                    showReconcile = false
                    writeOffTarget = item
                    writeOffDefaultQty = shortfall
                },
            )
        }
    }
}

@Composable
private fun WriteOffDialog(
    item: CostBasisService.InventoryItem,
    defaultQuantity: Long,
    onDismiss: () -> Unit,
    onConfirm: (quantity: Long, reason: String) -> Unit,
    onConvert: (quantity: Long, reason: String) -> Unit,
) {
    var qtyText by remember { mutableStateOf(defaultQuantity.coerceIn(1, item.remainingQty).toString()) }
    var reason by remember { mutableStateOf("") }
    val qty = qtyText.trim().toLongOrNull()
    val valid = qty != null && qty in 1..item.remainingQty

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.write_off_title, item.typeName)) },
        text = {
            Column {
                Text(
                    stringResource(Res.string.write_off_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = qtyText,
                    onValueChange = { qtyText = it },
                    label = { Text(stringResource(Res.string.quantity_max, formatNumber(item.remainingQty))) },
                    isError = !valid,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text(stringResource(Res.string.reason_optional)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onConfirm(qty!!, reason) }) { Text(stringResource(Res.string.write_off)) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
                TextButton(enabled = valid, onClick = { onConvert(qty!!, reason) }) { Text(stringResource(Res.string.convert_ellipsis)) }
            }
        },
    )
}

@Composable
private fun WriteOffHistoryDialog(
    characterId: Int?,
    corporationId: Int?,
    onDismiss: () -> Unit,
    onUndone: () -> Unit,
) {
    var adjustments by remember { mutableStateOf<List<InventoryAdjustmentDao.Adjustment>>(emptyList()) }
    val scope = rememberCoroutineScope()

    fun reload() {
        scope.launch(Dispatchers.IO) {
            val loaded = InventoryAdjustmentDao.getAll(characterId, corporationId)
            withContext(Dispatchers.Main) { adjustments = loaded }
        }
    }
    LaunchedEffect(characterId, corporationId) { reload() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.write_off_history)) },
        text = {
            if (adjustments.isEmpty()) {
                Text(stringResource(Res.string.no_write_offs), style = MaterialTheme.typography.bodySmall)
            } else {
                Column(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    adjustments.reversed().forEach { adj ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${adj.typeName} × ${adj.quantity}", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    listOf(adj.date.take(16), adj.reason).filter { it.isNotBlank() }.joinToString(" — "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    InventoryAdjustmentDao.delete(adj.id)
                                    withContext(Dispatchers.Main) {
                                        reload()
                                        onUndone()
                                    }
                                }
                            }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.Undo,
                                    contentDescription = stringResource(Res.string.undo_write_off),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.close)) }
        },
    )
}

private sealed class ReconcileState {
    data object Loading : ReconcileState()

    data class Error(
        val message: String,
    ) : ReconcileState()

    data class Done(
        val discrepancies: List<AssetReconciliationService.Discrepancy>,
    ) : ReconcileState()
}

// Refreshes the ESI asset snapshot then compares it against FIFO inventory (see
// AssetReconciliationService) -- surfaces exactly the drift a write-off is meant to correct,
// with a one-click shortcut into WriteOffDialog pre-filled with the missing quantity.
@Composable
private fun ReconcileDialog(
    inventory: Map<Int, CostBasisService.InventoryItem>,
    sellOrders: List<CharacterOrder>,
    characterId: Int?,
    corporationId: Int?,
    actingCharId: Int,
    onDismiss: () -> Unit,
    onWriteOff: (CostBasisService.InventoryItem, shortfall: Long) -> Unit,
) {
    var state by remember { mutableStateOf<ReconcileState>(ReconcileState.Loading) }

    LaunchedEffect(characterId, corporationId, actingCharId) {
        state =
            try {
                val discrepancies =
                    withContext(Dispatchers.IO) {
                        AssetReconciliationService.reconcile(inventory, sellOrders, characterId, corporationId, actingCharId)
                    }
                ReconcileState.Done(discrepancies)
            } catch (e: Exception) {
                ReconcileState.Error(e.message ?: getString(Res.string.failed_refresh_assets))
            }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.check_assets)) },
        text = {
            when (val s = state) {
                is ReconcileState.Loading -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(Res.string.refreshing_assets), style = MaterialTheme.typography.bodySmall)
                    }
                }

                is ReconcileState.Error -> {
                    Text(s.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                is ReconcileState.Done -> {
                    if (s.discrepancies.isEmpty()) {
                        Text(
                            stringResource(Res.string.no_discrepancies),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        Column(modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                            s.discrepancies.forEach { d ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(d.typeName, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            stringResource(
                                                Res.string.fifo_line,
                                                formatNumber(d.fifoQty),
                                                formatNumber(d.actualQty),
                                                formatNumber(d.shortfall),
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(onClick = {
                                        inventory[d.typeId]?.let { onWriteOff(it, d.shortfall) }
                                    }) { Text(stringResource(Res.string.write_off)) }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.close)) }
        },
    )
}
