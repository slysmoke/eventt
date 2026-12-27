package org.eventt.features.market

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.eventt.core.esi.EsiClient
import org.eventt.core.model.eveSigFigStep
import org.eventt.core.model.formatEveSigFigPrice
import org.eventt.ui.common.copyToClipboard
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.round

// Both eveSigFigStep (EVE price rounding: 4 significant figures, minimum 0.01 ISK precision)
// and formatEveSigFigPrice live in InterRegionQueue.kt (internal, module-visible) to avoid duplication.

data class PendingStationItem(
    val charId: Int,
    val typeId: Int,
    val typeName: String,
    val bestBuy: Double, // current best competing buy order — we step one tick above it to lead
    val volume: Long, // suggested buy quantity (after any volume modifier applied by the caller)
) {
    // Price to paste into the EVE buy-order dialog to become the new top buyer.
    val priceToSet: Double get() {
        val step = eveSigFigStep(bestBuy)
        return round(bestBuy / step) * step + step
    }
}

/**
 * Global queue of station-trading opportunities used by the keyboard hotkey.
 * Updated by MarketAnalysisScreen whenever results, selection, or the volume modifier change.
 *
 * Unlike PendingOrdersQueue (single phase), each item here is cycled through two phases:
 *   1. PRICE — open the item's market window in the EVE client and copy the buy price to paste.
 *   2. VOLUME — copy the suggested quantity to buy, then advance to the next item.
 * When `copyVolume` is turned off, phase 2 is skipped entirely (every press is price + advance).
 */
object StationTradingQueue {
    private enum class Phase { PRICE, VOLUME }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cursor = AtomicInteger(0)

    @Volatile private var queue: List<PendingStationItem> = emptyList()

    @Volatile private var phase: Phase = Phase.PRICE

    // Set once the hotkey has acted since the last update()/clear(): tells processPrevious
    // whether there is a last step to retreat from or the backward walk should enter the tail.
    @Volatile private var acted = false

    /** Whether the second hotkey press copies the suggested volume. Toggled from the UI. */
    @Volatile var copyVolume: Boolean = true

    /** The typeId most recently acted on. Observed by MarketAnalysisScreen to highlight the row. */
    private val _currentTypeId = MutableStateFlow<Int?>(null)
    val currentTypeId: StateFlow<Int?> = _currentTypeId

    val size: Int get() = queue.size

    /** Current 1-based position in the cycle, for display. */
    val currentPosition: Int get() {
        val q = queue
        return if (q.isEmpty()) 0 else (cursor.get() % q.size) + 1
    }

    fun update(items: List<PendingStationItem>) {
        queue = items
        cursor.set(0)
        phase = Phase.PRICE
        acted = false
    }

    fun clear() {
        queue = emptyList()
        cursor.set(0)
        phase = Phase.PRICE
        acted = false
        _currentTypeId.value = null
    }

    fun processNext() {
        val q = queue
        if (q.isEmpty()) return
        val item = q[cursor.get() % q.size]
        _currentTypeId.value = item.typeId

        if (phase == Phase.PRICE) {
            processPrice(item)
            if (copyVolume) {
                phase = Phase.VOLUME
            } else {
                cursor.incrementAndGet()
            }
        } else {
            copyToClipboard(item.volume.coerceAtLeast(1).toString())
            cursor.incrementAndGet()
            phase = Phase.PRICE
        }
        acted = true
    }

    /**
     * Process the previous step of the PRICE/VOLUME cycle — the mirror of [processNext]: each
     * press steps back one script step (PRICE(i) from VOLUME(i-1), VOLUME(i) from PRICE(i)),
     * wrapping at the head. A fresh queue enters at the tail item. The next [processNext]
     * re-visits the step performed before this call.
     */
    fun processPrevious() {
        val q = queue
        if (q.isEmpty()) return
        val n = q.size
        val i = cursor.get() % n

        when {
            phase == Phase.VOLUME -> {
                // Pending VOLUME(i): the step before the last-performed PRICE(i) is VOLUME(i-1).
                val p = (i - 1 + n) % n
                _currentTypeId.value = q[p].typeId
                copyToClipboard(q[p].volume.coerceAtLeast(1).toString())
                cursor.set(i)
                phase = Phase.PRICE
            }

            copyVolume -> {
                // Pending PRICE(i): the step before the last-performed VOLUME(i-1) is PRICE(i-1).
                val p = (i - 1 + n) % n
                processPrice(q[p])
                cursor.set(p)
                phase = Phase.VOLUME
            }

            acted -> {
                // copyVolume off: a press is a whole item, so retreat two steps to skip the item
                // acted on last (the next processNext re-visits it).
                val p = (i - 2 + n) % n
                processPrice(q[p])
                cursor.set((i - 1 + n) % n)
                phase = Phase.PRICE
            }

            else -> {
                // Fresh queue: enter at the tail item with the head pending.
                val p = (i - 1 + n) % n
                processPrice(q[p])
                cursor.set(0)
                phase = Phase.PRICE
            }
        }
        acted = true
    }

    private fun processPrice(item: PendingStationItem) {
        _currentTypeId.value = item.typeId
        // Copy before the ESI call, not after it: a quick second press (the quantity) would
        // otherwise copy first and be overwritten by this price when the round trip returns.
        copyToClipboard(formatEveSigFigPrice(item.priceToSet))
        scope.launch { runCatching { EsiClient.openMarketWindow(item.charId, item.typeId) } }
    }
}
