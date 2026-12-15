package org.eventt.features.market

import org.eventt.core.database.ActiveOrderDao
import org.eventt.core.database.StaticDataDao
import org.eventt.core.database.WalletDao
import kotlin.math.ceil
import kotlin.math.sqrt

// How far back a structural-break check and the strategy backtest look, independent of the live
// discount window (`lookbackDays`, typically far shorter) -- ESI keeps roughly 13 months of daily
// history, so this is close to the practical ceiling.
private const val LONG_HISTORY_DAYS = 365

// backtestDipStrategy needs at least this many days *beyond* the lookback window to actually
// simulate anything (the window itself has no day left to compare a price against). Fetching only
// ever up to a flat LONG_HISTORY_DAYS left zero such runway once lookbackDays approached it --
// e.g. lookbackDays = 360 needs 365 days of data just to run one simulated day, which real trading
// history (ESI omits no-trade days entirely) almost never fully has -- so the backtest silently
// went blank for any lookback set anywhere near the fetch ceiling. Shared with the check below so
// the two can't drift apart again.
internal const val BACKTEST_MIN_RUNWAY_DAYS = 5

internal fun org.eventt.core.model.MarketHistoryModel.epochDay() =
    java.time.LocalDate
        .parse(date.take(10))
        .toEpochDay()

// ─── Materials Investment (long-term dip-buying / DCA analysis) ───────────
//
// Idea: minerals, ice products, moon materials and PI materials (the "Materials" group under
// Manufacture & Research) are production *inputs* with continuous industry demand, so unlike a
// ship or module they don't structurally trend to zero -- their price mean-reverts around a
// mining/refining cost floor. That makes "buy more the further it drops below its own recent
// average" a reasonable long-horizon strategy for this specific market group, which is why the
// candidate list here is ranked purely by how far *below its own history* an item currently sits,
// not by margin or daily flip profit like the other two tabs.

internal data class MaterialCandidate(
    val typeId: Int,
    val typeName: String,
    val currentPrice: Double,
    // Live lowest sell order -- what a held position would realistically sell at right now (by
    // undercutting it), used for the "can I sell yet" profit figure. Null when nobody's selling.
    val bestAsk: Double? = null,
    val avgPrice: Double,
    val highPrice: Double,
    val lowPrice: Double,
    // (current - avg) / avg * 100 -- negative means currently cheap relative to its own history.
    val vsAvgPct: Double,
    // (current - high) / high * 100 -- always <= 0, how far below the lookback-window high it sits.
    val drawdownFromHighPct: Double,
    val trendPct: Double,
    val volatilityPct: Double,
    val dailyVolume: Long,
    // Your own current holding in this item, or null when no character is selected. Anchors the
    // buy ladder to your real cost basis instead of resetting to "current price" on every re-scan,
    // and drives the sell target, To Buy and the BUY/WAIT/SELL status.
    val position: MaterialPosition?,
    // Replaying this same discount rule over up to a year of this item's own history, or null when
    // there isn't enough history to do that meaningfully. Illustrative, not a guarantee.
    val backtest: BacktestResult?,
    // Price where the raw 28-day VWAP z-score hits +1 (see vwapBandPrice) -- the sell alert's level.
    val zSellPrice: Double? = null,
)

// Your current holding in one item -- physical stock plus listed sell orders, the moving-average
// cost of tracked buys (see txCostBasis; not the Orders tab's exact FIFO), and your open orders.
internal data class MaterialPosition(
    // Actual physical quantity in your assets right now (all locations), not net(buys - sells) --
    // materials commonly arrive without ever going through a wallet transaction at all (mining +
    // reprocessing being the obvious one for this exact market group), so a transaction-only count
    // silently reads as "not held" for stock you can see sitting in your hangar.
    val qtyHeld: Long,
    // Moving-average cost (pre-fee) of tracked market buys still held, reset whenever the position
    // was fully sold -- see txCostBasis. Reprocessed/manufactured/contracted stock has no purchase
    // price to average in, so this is null when no tracked buy is still held (the ladder then
    // anchors to the live price, same as not holding at all).
    val avgBuyPrice: Double?,
    // Your active market orders on this item. Stock listed in a sell order leaves the hangar (EVE
    // escrows it), so it isn't in the asset count -- qtyHeld above already includes listedQty.
    val listedQty: Long = 0,
    val listedPrice: Double? = null,
    val buyOrderQty: Long = 0,
    // ISK still committed to open buy orders (price x remaining) -- counts toward the allocation
    // the same as stock already bought, or a re-scan would recommend buying it twice.
    val buyOrderIsk: Double = 0.0,
    val buyOrderPrice: Double? = null,
) {
    val hasOrders get() = listedQty > 0 || buyOrderQty > 0
}

/**
 * Market fees, same model as the Orders tab's TaxConfig: a buy costs price + broker fee, a sell
 * nets price - sales tax - broker fee. Defaults (8% / 3%) match StaticDataDao's for a character
 * with no saved skills; the zero-fee instance keeps pure-math tests readable.
 */
internal data class MaterialFees(
    val salesTaxPct: Double = 8.0,
    val brokerFeePct: Double = 3.0,
) {
    val buyMultiplier get() = 1.0 + brokerFeePct / 100.0
    val sellMultiplier get() = (1.0 - (salesTaxPct + brokerFeePct) / 100.0).coerceAtLeast(0.01)

    companion object {
        val NONE = MaterialFees(0.0, 0.0)
    }
}

internal data class TxCostBasis(
    // Moving-average cost of what's still held from tracked buys; null when that's nothing.
    val avgCost: Double?,
    // Profit of every sell against the moving average at the time — all cycles. Net of the given
    // fees (gross when they're 0), the same convention as CostBasisService's FIFO.
    val realized: Double,
)

/**
 * Moving-average cost basis, reset whenever the position goes flat. A plain average of every buy
 * ever made kept counting lots long since sold — rebuy an item cheaper after a closed round trip
 * and its "avg buy" (and so break-even, sell target, realized) stayed anchored to the old price.
 * Sells beyond the tracked quantity (e.g. mined stock) don't touch the average.
 */
internal fun txCostBasis(
    transactions: List<WalletDao.RawTxRecord>,
    // Broker fee on a buy, and sales tax + broker fee on a sell, in % — only [TxCostBasis.realized]
    // uses them. A P2P trade pays neither.
    buyFeePct: Double = 0.0,
    sellFeePct: Double = 0.0,
): TxCostBasis {
    var qty = 0L
    // Pre-fee: callers add the broker fee themselves (MyTrades.costWithFee, fees.buyMultiplier). A P2P
    // buy paid no fee, so it goes in as price / (1 + fee) -- adding the fee back then gives what it
    // really cost, instead of charging it a broker fee it never paid.
    var avg = 0.0
    val buyMult = 1 + buyFeePct / 100
    var realized = 0.0
    for (t in transactions.sortedBy { it.date }) {
        if (t.isBuy) {
            val price = if (t.isP2p) t.unitPrice / buyMult else t.unitPrice
            avg = (avg * qty + price * t.quantity) / (qty + t.quantity)
            qty += t.quantity
        } else {
            val matched = minOf(qty, t.quantity.toLong())
            val net = if (t.isP2p) t.unitPrice else t.unitPrice * (1 - sellFeePct / 100)
            realized += (net - avg * buyMult) * matched
            qty -= matched
            if (qty == 0L) avg = 0.0
        }
    }
    return TxCostBasis(avg.takeIf { qty > 0 }, realized)
}

internal fun computeMaterialPosition(
    transactions: List<WalletDao.RawTxRecord>,
    assetQty: Long,
    orders: List<ActiveOrderDao.ActiveOrderRecord> = emptyList(),
    buyFeePct: Double = 0.0,
): MaterialPosition {
    val avgBuy = txCostBasis(transactions, buyFeePct).avgCost
    val sells = orders.filter { !it.isBuyOrder }
    val buys = orders.filter { it.isBuyOrder }
    val listed = sells.sumOf { it.volumeRemaining.toLong() }
    return MaterialPosition(
        qtyHeld = assetQty + listed,
        avgBuyPrice = avgBuy,
        listedQty = listed,
        listedPrice = sells.minOfOrNull { it.price },
        buyOrderQty = buys.sumOf { it.volumeRemaining.toLong() },
        buyOrderIsk = buys.sumOf { it.price * it.volumeRemaining },
        buyOrderPrice = buys.maxOfOrNull { it.price },
    )
}

internal enum class MaterialSortCol {
    NAME,
    CURRENT,
    AVG,
    DRAWDOWN,
    VS_AVG,
    TREND,
    VOLATILITY,
    VOLUME,
    HELD,
    BACKTEST,
    ALLOCATED,
    PROFIT,
    MARGIN,
}

internal fun sortMaterials(
    list: List<AllocatedMaterial>,
    col: MaterialSortCol,
    asc: Boolean,
): List<AllocatedMaterial> {
    val cmp: Comparator<AllocatedMaterial> =
        when (col) {
            MaterialSortCol.NAME -> {
                compareBy { it.candidate.typeName }
            }

            MaterialSortCol.CURRENT -> {
                compareBy { it.candidate.currentPrice }
            }

            MaterialSortCol.AVG -> {
                compareBy { it.candidate.avgPrice }
            }

            MaterialSortCol.DRAWDOWN -> {
                compareBy { it.candidate.drawdownFromHighPct }
            }

            MaterialSortCol.VS_AVG -> {
                compareBy { it.candidate.vsAvgPct }
            }

            MaterialSortCol.TREND -> {
                compareBy { if (it.candidate.trendPct.isNaN()) Double.NEGATIVE_INFINITY else it.candidate.trendPct }
            }

            MaterialSortCol.VOLATILITY -> {
                compareBy { it.candidate.volatilityPct }
            }

            MaterialSortCol.VOLUME -> {
                compareBy { it.candidate.dailyVolume }
            }

            MaterialSortCol.HELD -> {
                compareBy { it.candidate.position?.qtyHeld ?: 0L }
            }

            MaterialSortCol.BACKTEST -> {
                compareBy { it.candidate.backtest?.pnlPct ?: Double.NEGATIVE_INFINITY }
            }

            MaterialSortCol.ALLOCATED -> {
                compareBy { it.toBuyIsk }
            }

            MaterialSortCol.PROFIT -> {
                compareBy { it.sellTarget?.profitNow ?: Double.NEGATIVE_INFINITY }
            }

            MaterialSortCol.MARGIN -> {
                compareBy { it.sellTarget?.profitNowPct ?: Double.NEGATIVE_INFINITY }
            }
        }
    return if (asc) list.sortedWith(cmp) else list.sortedWith(cmp.reversed())
}

/**
 * Builds a dip-buying candidate for one type, or null if it fails a filter or lacks enough
 * history to judge. `currentPrice` is the live top buy order (the price to match/beat with your
 * own standing buy order), not a historical row -- history alone always lags real time by about a
 * day, and not the ask -- this tab is built around placing buy orders, not instant-buying.
 */
internal fun computeMaterialCandidate(
    typeId: Int,
    orders: List<Map<String, Any?>>,
    regionId: Int,
    lookbackDays: Int,
    minDailyVol: Long,
    minDiscountPct: Double,
    maxVolatilityPct: Double,
    // 0 = no floor. A flat item rarely dips far enough, or rebounds enough, to pay a round trip's fees.
    minVolatilityPct: Double = 0.0,
    historySource: String,
    // Don't start buying while the latest VWAP z-score (see latestVwapZ) is above this. Null = off.
    maxZ: Double? = null,
    excludeStructuralBreak: Boolean = true,
    // Pre-fetched and grouped by typeId once per Analyze run (one wallet-transactions read for the
    // whole scan), not looked up per-item -- see the Analyze coroutine in MaterialsInvestmentTab.
    myTransactionsByType: Map<Int, List<WalletDao.RawTxRecord>>? = null,
    // Same one-read-per-scan deal, keyed by typeId -> total quantity currently held across every
    // location -- the real "am I holding this" signal, since materials routinely arrive via mining
    // + reprocessing without ever creating a wallet transaction at all.
    myAssetQtyByType: Map<Int, Long>? = null,
    // Your active orders, grouped by typeId -- same one-read-per-scan deal.
    myOrdersByType: Map<Int, List<ActiveOrderDao.ActiveOrderRecord>>? = null,
    fees: MaterialFees = MaterialFees(),
    // Same take-profit the sell target uses (Ladder Step %), so the backtest replays the real exit.
    takeProfitPct: Double? = null,
): MaterialCandidate? {
    // Buy-order-oriented, not instant-buy: this tab's whole point is placing standing buy orders
    // at the ladder's target prices rather than paying the ask, so `currentPrice` is the top
    // competing bid -- what you'd need to match/beat -- not the best sell price.
    val buys = orders.filter { (it["is_buy_order"] as? Boolean) == true }
    if (buys.isEmpty()) return null
    val currentPrice = buys.maxOf { (it["price"] as? Number)?.toDouble() ?: 0.0 }
    if (currentPrice <= 0.0) return null
    val bestAsk =
        orders
            .filter { (it["is_buy_order"] as? Boolean) == false }
            .mapNotNull { (it["price"] as? Number)?.toDouble()?.takeIf { p -> p > 0 } }
            .minOrNull()

    val position =
        if (myTransactionsByType != null || myAssetQtyByType != null) {
            computeMaterialPosition(
                myTransactionsByType?.get(typeId).orEmpty(),
                myAssetQtyByType?.get(typeId) ?: 0L,
                myOrdersByType?.get(typeId).orEmpty(),
                fees.brokerFeePct,
            )
        } else {
            null
        }
    // A position you actually bought into stays on the list regardless of the entry filters below
    // -- those decide whether to *start* buying, and once the price recovers (the whole point)
    // they'd otherwise drop the item exactly when it's time to sell it.
    val holding = position != null && ((position.qtyHeld > 0 && position.avgBuyPrice != null) || position.hasOrders)

    // Fetched once at whichever is longer -- the live discount window still only looks at its own
    // `lookbackDays` prefix of this, while the structural-break check and the backtest use the
    // full thing.
    val fullHistory =
        fetchHistory(typeId, regionId, historySource, days = maxOf(lookbackDays + BACKTEST_MIN_RUNWAY_DAYS, LONG_HISTORY_DAYS))
    // The last lookbackDays calendar days, not rows: ESI omits no-trade days, so for a thin item
    // `take(lookbackDays)` reached back months and compared today's price with a stale average.
    val cutoff =
        java.time.LocalDate
            .now()
            .toEpochDay() - lookbackDays
    val window = fullHistory.filter { it.epochDay() > cutoff }
    // Require most of the window to actually have trades -- a couple of stale rows scattered over
    // months isn't enough to call today's price "cheap" or "expensive" relative to.
    if (window.size < (lookbackDays / 3).coerceAtLeast(5)) return null

    val avgPrice = window.map { it.average }.average()
    if (avgPrice <= 0.0) return null
    val highPrice = window.maxOf { it.highest.takeIf { h -> h > 0 } ?: it.average }
    val lowPrice = window.minOf { it.lowest.takeIf { l -> l > 0 } ?: it.average }

    val variance = window.map { (it.average - avgPrice) * (it.average - avgPrice) }.average()
    val volatilityPct = sqrt(variance) / avgPrice * 100.0
    if (!holding && maxVolatilityPct > 0.0 && volatilityPct > maxVolatilityPct) return null
    if (!holding && minVolatilityPct > 0.0 && volatilityPct < minVolatilityPct) return null

    val dailyVolume = medianDailyVolume(fullHistory, lookbackDays)
    if (!holding && dailyVolume < minDailyVol) return null

    if (!holding && maxZ != null && (latestVwapZ(fullHistory) ?: maxZ) > maxZ) return null

    val vsAvgPct = (currentPrice - avgPrice) / avgPrice * 100.0
    // Not currently cheap enough vs its own history.
    if (!holding && vsAvgPct > -minDiscountPct) return null

    // A genuine break to a new multi-month low is a different animal from a routine dip inside a
    // stable range -- could be a balance-patch obsolescence, a permanent supply shift, etc. -- so
    // by default it's excluded rather than fed straight into the ladder as "just a deeper buy."
    val structuralFloor = fullHistory.minOf { it.lowest.takeIf { l -> l > 0 } ?: it.average }
    if (!holding && excludeStructuralBreak && structuralFloor > 0.0 &&
        currentPrice <= structuralFloor
    ) {
        return null
    }

    val type = StaticDataDao.getTypeById(typeId) ?: return null
    return MaterialCandidate(
        typeId = typeId,
        typeName = type.name,
        currentPrice = currentPrice,
        bestAsk = bestAsk,
        avgPrice = avgPrice,
        highPrice = highPrice,
        lowPrice = lowPrice,
        vsAvgPct = vsAvgPct,
        drawdownFromHighPct = if (highPrice > 0) (currentPrice - highPrice) / highPrice * 100.0 else 0.0,
        trendPct = compute7dChange(fullHistory),
        volatilityPct = volatilityPct,
        dailyVolume = dailyVolume,
        position = position,
        backtest = backtestDipStrategy(fullHistory, lookbackDays, minDiscountPct, fees, takeProfitPct, maxZ, Z_SELL),
        zSellPrice = vwapBandPrice(fullHistory, Z_SELL),
    )
}

// ─── Backtest: replay the same "buy when below the trailing N-day average by X%" rule over this
// item's own history, to show what it would actually have returned rather than asking for trust.
// ────────────────────────────────────────────────────────────────────────────────────────────

internal data class BacktestResult(
    val buySignals: Int,
    // How many times the take-profit sold the whole simulated position.
    val roundTrips: Int,
    // Realized profit + the open remainder marked at what selling would net, as % of the most
    // capital that was ever tied up at once (not of every buy summed: re-used ISK after a sell
    // would otherwise count twice and understate the return).
    val pnlPct: Double,
    // The worst that same P&L% ever sat at along the way -- how much red you'd have had to
    // stomach, not just where it ended up.
    val worstDrawdownPct: Double,
)

// `iskPerSignal` is an arbitrary fixed notional deployed on every qualifying day -- it cancels out
// of every ratio this returns (pnl%, drawdown%), so its exact value doesn't matter; it's not a
// setting because there's nothing meaningful to tune it to.
private const val BACKTEST_ISK_PER_SIGNAL = 1_000_000.0

// The z-score the sell alert watches for, and the backtest's z exit.
internal const val Z_SELL = 1.0

/**
 * Replays this tab's strategy over an item's own daily history: buy a fixed notional (+ broker
 * fee) on every day the average sits [minDiscountPct] under the trailing [lookbackDays] average,
 * and — when [takeProfitPct] is set — sell the whole position the first day selling would net
 * cost + that %, after tax and broker fee, then start over. Null takeProfitPct = buy and hold.
 * The 28-day VWAP z-score joins in the way it does live: no buys while the smoothed z is above
 * [maxZ] (the Max Z filter), and a sell as soon as the raw z reaches [sellAtZ] without a loss
 * (the sell alert with its break-even floor) — whichever exit comes first.
 * Daily average prices, not real fills: illustrative, not a guarantee.
 */
internal fun backtestDipStrategy(
    history: List<org.eventt.core.model.MarketHistoryModel>,
    lookbackDays: Int,
    minDiscountPct: Double,
    fees: MaterialFees = MaterialFees.NONE,
    takeProfitPct: Double? = null,
    maxZ: Double? = null,
    sellAtZ: Double? = null,
): BacktestResult? {
    val asc = history.sortedBy { it.date }
    val days = asc.map { it.epochDay() }
    // Not enough history to replay the rule meaningfully.
    if (asc.isEmpty() || days.last() - days.first() < lookbackDays + BACKTEST_MIN_RUNWAY_DAYS) return null
    val prices = asc.map { it.average }
    val rawZ = vwapZScore(prices, vwap(prices, asc.map { it.volume.toDouble() }, Z_FILTER_PERIOD), Z_FILTER_PERIOD)
    val smoothZ = ema(rawZ, VWAP_SMOOTH)

    var qty = 0.0
    var openCost = 0.0
    var realized = 0.0
    var peakCapital = 0.0
    var worstPnlPct = 0.0
    var signals = 0
    var trips = 0

    fun pnlPct(price: Double) = (realized + qty * price * fees.sellMultiplier - openCost) / peakCapital * 100.0

    // Same calendar-day window as the live scan: rows of the lookbackDays days before day i.
    var from = 0
    for (i in asc.indices) {
        if (days[i] - days.first() < lookbackDays) continue
        while (days[from] <= days[i] - lookbackDays - 1) from++
        val price = asc[i].average
        if (price <= 0.0) continue
        val proceeds = qty * price * fees.sellMultiplier
        val takeProfit = takeProfitPct != null && proceeds >= openCost * (1.0 + takeProfitPct / 100.0)
        val zSell = sellAtZ != null && proceeds >= openCost && (rawZ[i] ?: Double.NEGATIVE_INFINITY) >= sellAtZ
        if (qty > 0 && (takeProfit || zSell)) {
            realized += proceeds - openCost
            qty = 0.0
            openCost = 0.0
            trips++
        } else {
            val window = asc.subList(from, i)
            val windowAvg = if (window.size >= (lookbackDays / 3).coerceAtLeast(5)) window.map { it.average }.average() else 0.0
            val zOk = maxZ == null || (smoothZ[i] ?: maxZ) <= maxZ
            if (zOk && windowAvg > 0.0 && price <= windowAvg * (1.0 - minDiscountPct / 100.0)) {
                qty += BACKTEST_ISK_PER_SIGNAL / (price * fees.buyMultiplier)
                openCost += BACKTEST_ISK_PER_SIGNAL
                peakCapital = maxOf(peakCapital, openCost)
                signals++
            }
        }
        if (peakCapital > 0.0) worstPnlPct = minOf(worstPnlPct, pnlPct(price))
    }
    if (peakCapital <= 0.0) return null
    return BacktestResult(
        buySignals = signals,
        roundTrips = trips,
        pnlPct = pnlPct(asc.last().average),
        worstDrawdownPct = worstPnlPct,
    )
}

// One rung of the dip-buying ladder: buy `iskAmount` more once price reaches `triggerPrice`. Later
// levels (deeper price drops) carry a bigger weight than earlier ones -- "buy more the further it
// falls" is the whole point of a materials DCA ladder, not an equal-size split.
internal data class LadderLevel(
    val level: Int,
    val triggerPrice: Double,
    val iskAmount: Double,
    val qty: Long,
    // True when the current price has already reached/passed this trigger -- happens when the
    // ladder is anchored to a real (held) cost basis that's above where the price sits right now,
    // meaning this rung should already have been bought rather than being a future target.
    val alreadyTriggered: Boolean,
)

// What to do with an item right now. SELL wins over BUY: a position that has reached its take-profit
// target is the actionable thing, not topping it up.
// BUYING / ON_SALE: you already have orders working on that side -- nothing to do but wait for fills.
internal enum class MaterialAction { BUY, BUYING, WAIT, SELL, ON_SALE }

// Why a held position is WAIT rather than BUY, most fundamental blocker first.
internal enum class WaitReason {
    // Price isn't below its own market average, so it gets no budget share at all.
    NO_DISCOUNT,

    // Discounted, but ranked outside the top Max items by opportunity.
    NOT_RANKED,

    // Held cost + open buy orders already fill its budget share.
    FULL,

    // Share left, but the bid isn't a ladder step under your average cost yet.
    NOT_DEEP_ENOUGH,
}

// Take-profit plan for a held position: sell the whole stack in one order (EVE can't import a
// multi-rung sell list, so a split ladder only meant more manual order edits).
internal data class SellTarget(
    val qty: Long,
    // Lowest sell price that clears your average cost + take-profit % after sales tax and broker fee.
    val targetPrice: Double,
    // Lowest sell price that gets your average cost back after all fees (take-profit 0).
    val breakEvenPrice: Double,
    // Net profit (after fees) selling the whole stack at the current lowest ask, and as % of cost.
    // Null when nobody is selling to price against.
    val profitNow: Double?,
    val profitNowPct: Double?,
)

internal data class AllocatedMaterial(
    val candidate: MaterialCandidate,
    // Target exposure for this item from the budget split.
    val allocatedIsk: Double,
    // Allocation minus what you already hold (at cost) -- what's actually left to buy. Zero once
    // the position is full, which is what stops a position you're just waiting to sell from
    // being recommended as a buy on every re-scan.
    val toBuyIsk: Double,
    val ladder: List<LadderLevel>,
    val sellTarget: SellTarget?,
    val action: MaterialAction?,
    val waitReason: WaitReason? = null,
    // Held cost (incl. buy broker fee) plus ISK in open buy orders -- for the WAIT explanation.
    val committedIsk: Double = 0.0,
    // Bid at or below which a held position tops up again (avg cost minus one ladder step).
    val topUpPrice: Double? = null,
)

/**
 * Spreads `totalBudget` across the most-discounted candidates, weighted by how far below their
 * own average price they currently sit, and capped per item both by `maxPerItemPct` of the budget
 * and by a liquidity ceiling (`liquidityDays` worth of the item's own median daily trading value --
 * don't park more ISK in one material than the market could plausibly absorb). Items you hold are
 * always returned (with their sell plan), even when they no longer rank for a share of the budget.
 */
internal fun allocateBudget(
    candidates: List<MaterialCandidate>,
    totalBudget: Double,
    maxItems: Int,
    maxPerItemPct: Double,
    liquidityDays: Double,
    ladderLevels: Int,
    ladderStepPct: Double,
    fees: MaterialFees = MaterialFees.NONE,
    takeProfitPct: Double = ladderStepPct,
): List<AllocatedMaterial> {
    if (candidates.isEmpty()) return emptyList()

    // Rank by total ISK opportunity -- discount depth times how much of the item actually trades
    // per day -- not by discount % alone. A thin item down 40% on 2 units/day is a smaller real
    // opportunity than a liquid material down 8% that moves billions/day in volume, but ranking on
    // vsAvgPct alone put the thin one first and let maxItems cut the liquid, actually-profitable
    // one before it ever got a share of the budget.
    fun opportunity(c: MaterialCandidate) = (-c.vsAvgPct).coerceAtLeast(0.0) * c.dailyVolume * c.currentPrice

    val picked =
        if (totalBudget > 0.0 && maxItems > 0) {
            candidates.filter { opportunity(it) > 0.0 }.sortedByDescending { opportunity(it) }.take(maxItems)
        } else {
            emptyList()
        }
    val weights = picked.map { opportunity(it) }

    val caps =
        picked.map { c ->
            minOf(totalBudget * maxPerItemPct / 100.0, c.dailyVolume * c.currentPrice * liquidityDays)
        }

    val alloc = DoubleArray(picked.size)
    var remaining = totalBudget
    val active = picked.indices.toMutableSet()
    // ponytail: two-pass proportional water-filling rather than an iterative solver -- this is an
    // advisory split for a human to review before manually placing orders, not an exact optimizer,
    // so leftover ISK from a capped item not perfectly redistributing on the first pass is fine.
    repeat(2) {
        if (active.isEmpty() || remaining <= 0.01) return@repeat
        val activeWeightSum = active.sumOf { weights[it] }
        if (activeWeightSum <= 0.0) return@repeat
        for (i in active.toList()) {
            val want = remaining * weights[i] / activeWeightSum
            val room = (caps[i] - alloc[i]).coerceAtLeast(0.0)
            alloc[i] += minOf(want, room)
        }
        remaining = totalBudget - alloc.sum()
        active.removeAll { alloc[it] >= caps[it] - 0.01 }
    }

    val allocById = picked.indices.associate { picked[it].typeId to alloc[it] }
    val held =
        candidates.filter { c ->
            val p = c.position
            c.typeId !in allocById && p != null && ((p.qtyHeld > 0 && p.avgBuyPrice != null) || p.hasOrders)
        }
    // ponytail: ISK freed by an already-full position isn't redistributed to other items -- the
    // budget reads as "target exposure", and a re-scan after selling frees it up again anyway.
    return (picked + held).mapNotNull { c ->
        val allocated = allocById[c.typeId] ?: 0.0
        val position = c.position
        // What the held stack cost including the broker fee paid to buy it.
        val heldCost =
            if (position != null && position.qtyHeld > 0) {
                position.qtyHeld * (position.avgBuyPrice ?: c.currentPrice) * fees.buyMultiplier
            } else {
                0.0
            }
        val inBuyOrders = position?.buyOrderIsk ?: 0.0
        // Only average down, and only once price is a full ladder step under the cost basis --
        // topping up near or above it barely moves (or raises) the average.
        val topUpPrice = position?.avgBuyPrice?.takeIf { position.qtyHeld > 0 }?.let { it * (1.0 - ladderStepPct / 100.0) }
        val notDeepEnough = topUpPrice != null && c.currentPrice > topUpPrice
        val room = (allocated - heldCost - inBuyOrders).coerceAtLeast(0.0)
        val toBuy = if (notDeepEnough) 0.0 else room
        val unlisted = position?.let { it.qtyHeld - it.listedQty } ?: 0L
        val sell = buildSellTarget(c, fees, takeProfitPct)
        val action =
            when {
                // Only stock not already on the market is actionable for SELL.
                sell != null && unlisted > 0 && c.bestAsk != null && c.bestAsk >= sell.targetPrice -> MaterialAction.SELL

                toBuy > 1.0 -> MaterialAction.BUY

                position?.buyOrderQty?.let { it > 0 } == true -> MaterialAction.BUYING

                position?.listedQty?.let { it > 0 } == true -> MaterialAction.ON_SALE

                heldCost > 0.0 -> MaterialAction.WAIT

                else -> null
            }
        if (action == null) return@mapNotNull null
        val waitReason =
            when {
                action != MaterialAction.WAIT -> null
                allocated <= 0.0 && c.vsAvgPct >= 0.0 -> WaitReason.NO_DISCOUNT
                allocated <= 0.0 -> WaitReason.NOT_RANKED
                room <= 1.0 -> WaitReason.FULL
                else -> WaitReason.NOT_DEEP_ENOUGH
            }
        AllocatedMaterial(
            candidate = c,
            allocatedIsk = allocated,
            // SELL outranks a remaining budget share -- showing both read as "sell it and buy more".
            toBuyIsk = if (action == MaterialAction.BUY) toBuy else 0.0,
            ladder = if (action == MaterialAction.BUY) buildLadder(c, toBuy, ladderLevels, ladderStepPct, fees) else emptyList(),
            sellTarget = sell,
            action = action,
            waitReason = waitReason,
            committedIsk = heldCost + inBuyOrders,
            topUpPrice = topUpPrice,
        )
    }
}

private fun buildLadder(
    candidate: MaterialCandidate,
    isk: Double,
    levels: Int,
    stepPct: Double,
    fees: MaterialFees,
): List<LadderLevel> {
    if (isk <= 0.0 || levels <= 0) return emptyList()
    // Anchor to your real average cost when you're already holding a position underwater (below
    // your own cost basis) -- otherwise every re-scan resets the ladder to "current price and
    // down," which drifts the trigger prices with every tick instead of measuring further downside
    // from where you actually bought in. Not anchored when you're not holding, or already above
    // cost, since there's no real entry to measure a *further* drop from in that case.
    val position = candidate.position
    val anchor =
        if (position != null && position.qtyHeld > 0 && position.avgBuyPrice != null && position.avgBuyPrice > candidate.currentPrice) {
            position.avgBuyPrice
        } else {
            candidate.currentPrice
        }
    // Rung L sits stepPct*(L-1) % under the anchor: past 100 % it would be priced at or below zero
    // and still take a share of the ISK (25 levels x 5 % pasted 0.01 ISK into EVE). Deeper rungs are dropped.
    val usable = if (stepPct > 0) minOf(levels, ceil(100.0 / stepPct).toInt()) else levels
    val weightSum = usable * (usable + 1) / 2.0
    val rungs =
        (1..usable).map { level ->
            anchor * (1.0 - stepPct / 100.0 * (level - 1)) to isk * level / weightSum
        }
    // Rungs the market has already fallen through (priced at or above the live top bid) would
    // mean bidding above the market -- overpaying for what the top bid can buy right now. They
    // collapse into one rung at the live bid carrying their combined ISK; the rest stay below it.
    val (crossed, ahead) = rungs.partition { (trigger, _) -> trigger >= candidate.currentPrice }
    val merged = crossed.takeIf { it.isNotEmpty() }?.let { listOf(candidate.currentPrice to it.sumOf { (_, share) -> share }) }
    return (merged.orEmpty() + ahead).mapIndexed { i, (trigger, share) ->
        LadderLevel(
            level = i + 1,
            triggerPrice = trigger,
            iskAmount = share,
            // The rung's ISK covers the broker fee too, so fewer units than share / price.
            qty = if (trigger > 0) (share / (trigger * fees.buyMultiplier)).toLong() else 0L,
            alreadyTriggered = trigger >= candidate.currentPrice,
        )
    }
}

internal fun buildSellTarget(
    candidate: MaterialCandidate,
    fees: MaterialFees,
    takeProfitPct: Double,
): SellTarget? {
    val position = candidate.position ?: return null
    val price = position.avgBuyPrice
    if (position.qtyHeld <= 0 || price == null || price <= 0.0) return null
    // Cost per unit including the buy-side broker fee; the target nets cost + take-profit after
    // sales tax and the sell-side broker fee.
    val avgCost = price * fees.buyMultiplier
    val target = avgCost * (1.0 + takeProfitPct / 100.0) / fees.sellMultiplier
    val profitNow = candidate.bestAsk?.let { ask -> (ask * fees.sellMultiplier - avgCost) * position.qtyHeld }
    return SellTarget(
        qty = position.qtyHeld,
        targetPrice = target,
        breakEvenPrice = avgCost / fees.sellMultiplier,
        profitNow = profitNow,
        profitNowPct = profitNow?.let { it / (avgCost * position.qtyHeld) * 100.0 },
    )
}
