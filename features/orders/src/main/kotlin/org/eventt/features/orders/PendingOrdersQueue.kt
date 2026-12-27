package org.eventt.features.orders

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.eventt.core.database.StaticDataDao
import org.eventt.core.esi.EsiClient
import org.eventt.core.model.eveOutbidPrice
import org.eventt.core.model.eveUndercutPrice
import org.eventt.core.model.formatEveSigFigPrice
import org.eventt.ui.common.copyToClipboard

data class PendingOrder(
    val charId: Int,
    val orderId: Long,
    val typeId: Int,
    val typeName: String,
    val isBuyOrder: Boolean,
    val regionId: Int,
    val ownPrice: Double,
    val bestCompetingPrice: Double?,
    // Best buy reaching the order's station — the SellGuard clamps sells against it.
    val bestBuyPrice: Double? = null,
    // Same-station competitor sells sorted ascending — the IGNORE mode skips the ones inside the buy zone.
    val stationSells: List<Double> = emptyList(),
    val isBeaten: Boolean,
) {
    // Price to paste into the EVE modify-order dialog to beat the competition by [UndercutTicks] steps.
    // Buys outbid safely upward; sells go through [guardedSellPrice] so the result can't land on the buy order.
    val priceToSet: Double get() =
        if (isBuyOrder) {
            if (isBeaten && bestCompetingPrice != null) beatPrice(bestCompetingPrice, true) else ownPrice
        } else {
            guardedSellPrice(
                ownPrice = ownPrice,
                undercutTarget = bestCompetingPrice.takeIf { isBeaten },
                bestBuy = bestBuyPrice,
                stationSells = stationSells,
                undercutTicks = UndercutTicks.count,
                mode = SellGuard.mode,
                ignoreTicks = SellGuard.ignoreTicks,
            ) ?: ownPrice
        }

    // Would the *unguarded* one-tick undercut of this sell land on the best buy order (instant buyout)?
    // Drives the "no dangerous" cycle filter; always false for buys, which outbid safely upward.
    val isDangerous: Boolean
        get() = !isBuyOrder && dangerousSellPrice(ownPrice, bestCompetingPrice.takeIf { isBeaten }, bestBuyPrice, UndercutTicks.count)
}

/** [UndercutTicks.count] EVE price ticks past [best]: above a bid for a buy order, under an ask for a sell. */
internal fun beatPrice(
    best: Double,
    isBuy: Boolean,
    ticks: Int = UndercutTicks.count,
): Double = if (isBuy) eveOutbidPrice(best, ticks) else eveUndercutPrice(best, ticks)

/**
 * How many price ticks the Orders hotkey / row action steps past the best competing order. One tick
 * wins the top spot by the minimum; more gives a buffer against the next 0.01-ISK war.
 */
object UndercutTicks {
    private const val SETTING = "orders.undercut_ticks"
    val CHOICES = listOf(1, 2, 3, 5, 10)

    // Read once, then kept in memory: priceToSet runs on the hotkey path.
    @Volatile
    private var cached: Int? = null

    var count: Int
        get() =
            cached
                ?: (runCatching { StaticDataDao.getSetting(SETTING) }.getOrNull()?.toIntOrNull()?.coerceAtLeast(1) ?: 1)
                    .also { cached = it }
        set(value) {
            cached = value
            StaticDataDao.setSetting(SETTING, value.toString())
        }
}

/**
 * Global queue of active orders used by the keyboard hotkey.
 * Updated by OrdersScreen whenever orders or market comparisons change.
 * Beaten orders are sorted first so the most urgent ones get cycled first.
 */
object PendingOrdersQueue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var queue: List<PendingOrder> = emptyList()

    // The order the hotkey acted on last. The cycle position derives from it by orderId, so a
    // queue update (auto price refresh, resort) keeps the user's place instead of resetting it.
    @Volatile private var lastOrderId: Long? = null

    /** When on, the hotkey cycles only orders currently beaten by a competitor. Toggled from the UI. */
    @Volatile var onlyBeaten: Boolean = false

    /**
     * When on, the hotkey visits one order per item (same character, type, side and region): EVE
     * opens the same market window for all of them, so the rest are just extra keystrokes. The
     * kept one is the most urgent (beaten sort first).
     */
    @Volatile var skipDuplicates: Boolean = false

    /** When on, the hotkey skips sells whose unguarded beat price would land on the best buy order. */
    @Volatile var excludeDangerous: Boolean = false

    // One-shot override set by selecting a row in OrdersScreen: the next hotkey press acts on
    // this order (then the cycle continues from there) instead of wherever the cycle left off.
    @Volatile private var nextOrderId: Long? = null

    /** Make the next hotkey press start from [orderId] — set when the user selects an order row. */
    fun startFrom(orderId: Long) {
        nextOrderId = orderId
    }

    // Set by the app shell at startup; invoked with (title, message) when orders newly become
    // beaten. Lives here because features:orders has no tray icon or windowing of its own.
    @Volatile var notifier: ((title: String, message: String) -> Unit)? = null

    /** The orderId most recently opened via the hotkey. Observed by OrdersScreen to highlight the row. */
    private val _currentOrderId = MutableStateFlow<Long?>(null)
    val currentOrderId: StateFlow<Long?> = _currentOrderId

    private fun active(): List<PendingOrder> {
        val q = if (onlyBeaten) queue.filter { it.isBeaten } else queue
        val r = if (excludeDangerous) q.filterNot { it.isDangerous } else q
        return if (skipDuplicates) r.distinctBy { listOf(it.charId, it.typeId, it.isBuyOrder, it.regionId) } else r
    }

    // Index of the order the next hotkey press will act on: the one after the last-processed
    // order, by id. If that order left the queue (no longer beaten, filter change), indexOfFirst
    // returns -1 and the cycle restarts at the most urgent entry.
    private fun nextIndex(q: List<PendingOrder>): Int {
        nextOrderId?.let { id ->
            val i = q.indexOfFirst { it.orderId == id }
            if (i >= 0) return i
        }
        return (q.indexOfFirst { it.orderId == lastOrderId } + 1) % q.size
    }

    // Index of the order the previous-order hotkey acts on: the one before the last-processed
    // order, by id. With no cycle position yet it enters from the tail (the mirror of nextIndex's
    // -1 → head); if the last order left the queue, it also restarts at the tail.
    private fun prevIndex(q: List<PendingOrder>): Int {
        nextOrderId?.let { id ->
            val i = q.indexOfFirst { it.orderId == id }
            if (i >= 0) return i
        }
        val i = q.indexOfFirst { it.orderId == lastOrderId }
        return if (i == -1) q.size - 1 else (i - 1 + q.size) % q.size
    }

    val size: Int get() = active().size

    /** Current 1-based position in the cycle (the next order the hotkey acts on), for display. */
    val currentPosition: Int get() {
        val q = active()
        return if (q.isEmpty()) 0 else nextIndex(q) + 1
    }

    /**
     * Replace the queue. Beaten orders sort first, then dangerous sells (the buyout-bait ones), then
     * the rest — alphabetically by name within each group.
     */
    fun update(orders: List<PendingOrder>) {
        queue =
            orders.sortedWith(
                compareBy<PendingOrder> { cycleRank(it) }.thenBy { it.typeName },
            )
    }

    // Cycle priority: beaten first, then dangerous sells, then everything else.
    private fun cycleRank(o: PendingOrder): Int =
        when {
            o.isBeaten -> 0
            o.isDangerous -> 1
            else -> 2
        }

    fun clear() {
        queue = emptyList()
        lastOrderId = null
        nextOrderId = null
        _currentOrderId.value = null
    }

    /**
     * Process the next order in the cycle:
     *   1. Open its market window in the running EVE client
     *   2. Copy the overbid/undercut price (or own price if no competition) to clipboard
     */
    fun processNext() {
        val q = active()
        if (q.isEmpty()) return
        process(q[nextIndex(q)])
    }

    /**
     * Process the previous order in the cycle — the mirror of [processNext]: step back from the
     * last-processed order, wrapping at the head, so the next [processNext] re-visits the order
     * acted on before this call.
     */
    fun processPrevious() {
        val q = active()
        if (q.isEmpty()) return
        process(q[prevIndex(q)])
    }

    private fun process(order: PendingOrder) {
        nextOrderId = null
        lastOrderId = order.orderId
        _currentOrderId.value = order.orderId
        // Copy before the ESI call: two quick presses would otherwise race, and the first order's
        // price could land after the second's.
        copyToClipboard(formatEveSigFigPrice(order.priceToSet))
        scope.launch { runCatching { EsiClient.openMarketWindow(order.charId, order.typeId) } }
    }
}
