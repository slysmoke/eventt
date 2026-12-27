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

data class PendingRegionItem(
    val charId: Int,
    val typeId: Int,
    val typeName: String,
    val price: Double,
    // true when `price` is a competing buy order you need to outbid (BUY_TO_* trade types — you
    // place your own buy order at the source region and wait for it to fill); false when it's an
    // existing sell order you just click "buy" on directly (SELL_TO_* trade types — the price is
    // already fixed by the seller, so there's nothing to outbid).
    val isCompetitiveBid: Boolean,
    val volume: Long,
) {
    val priceToSet: Double get() =
        if (isCompetitiveBid) {
            val step = eveSigFigStep(price)
            round(price / step) * step + step
        } else {
            price
        }
}

private enum class RegionPhase { PRICE, VOLUME }

/**
 * Global queue of inter-region opportunities used by the keyboard hotkey — mirrors
 * StationTradingQueue's two-phase price/volume cycle, but only ever drives the *acquisition*
 * (buy-region) leg: open the item's market window in the EVE client and copy the price to
 * bid/pay, then on the second press the suggested quantity to buy, then advance. The sell leg
 * happens later at a different station once the goods have actually been hauled there, so it
 * isn't part of this immediate cycle.
 */
object InterRegionQueue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cursor = AtomicInteger(0)

    @Volatile private var queue: List<PendingRegionItem> = emptyList()

    @Volatile private var phase: RegionPhase = RegionPhase.PRICE

    // Set once the hotkey has acted since the last update()/clear(): tells processPrevious
    // whether there is a last step to retreat from or the backward walk should enter the tail.
    @Volatile private var acted = false

    /** Whether the second hotkey press copies the suggested volume. Toggled from the UI. */
    @Volatile var copyVolume: Boolean = true

    /** The typeId most recently acted on. Observed by InterRegionTab to highlight the row. */
    private val _currentTypeId = MutableStateFlow<Int?>(null)
    val currentTypeId: StateFlow<Int?> = _currentTypeId

    val size: Int get() = queue.size

    /** Current 1-based position in the cycle, for display. */
    val currentPosition: Int get() {
        val q = queue
        return if (q.isEmpty()) 0 else (cursor.get() % q.size) + 1
    }

    fun update(items: List<PendingRegionItem>) {
        queue = items
        cursor.set(0)
        phase = RegionPhase.PRICE
        acted = false
    }

    fun clear() {
        queue = emptyList()
        cursor.set(0)
        phase = RegionPhase.PRICE
        acted = false
        _currentTypeId.value = null
    }

    fun processNext() {
        val q = queue
        if (q.isEmpty()) return
        val item = q[cursor.get() % q.size]
        _currentTypeId.value = item.typeId

        if (phase == RegionPhase.PRICE) {
            processPrice(item)
            if (copyVolume) {
                phase = RegionPhase.VOLUME
            } else {
                cursor.incrementAndGet()
            }
        } else {
            copyToClipboard(item.volume.coerceAtLeast(1).toString())
            cursor.incrementAndGet()
            phase = RegionPhase.PRICE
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
            phase == RegionPhase.VOLUME -> {
                // Pending VOLUME(i): the step before the last-performed PRICE(i) is VOLUME(i-1).
                val p = (i - 1 + n) % n
                _currentTypeId.value = q[p].typeId
                copyToClipboard(q[p].volume.coerceAtLeast(1).toString())
                cursor.set(i)
                phase = RegionPhase.PRICE
            }

            copyVolume -> {
                // Pending PRICE(i): the step before the last-performed VOLUME(i-1) is PRICE(i-1).
                val p = (i - 1 + n) % n
                processPrice(q[p])
                cursor.set(p)
                phase = RegionPhase.VOLUME
            }

            acted -> {
                // copyVolume off: a press is a whole item, so retreat two steps to skip the item
                // acted on last (the next processNext re-visits it).
                val p = (i - 2 + n) % n
                processPrice(q[p])
                cursor.set((i - 1 + n) % n)
                phase = RegionPhase.PRICE
            }

            else -> {
                // Fresh queue: enter at the tail item with the head pending.
                val p = (i - 1 + n) % n
                processPrice(q[p])
                cursor.set(0)
                phase = RegionPhase.PRICE
            }
        }
        acted = true
    }

    private fun processPrice(item: PendingRegionItem) {
        _currentTypeId.value = item.typeId
        // Copy before the ESI call, not after it: a quick second press (the quantity) would
        // otherwise copy first and be overwritten by this price when the round trip returns.
        copyToClipboard(formatEveSigFigPrice(item.priceToSet))
        scope.launch { runCatching { EsiClient.openMarketWindow(item.charId, item.typeId) } }
    }
}
