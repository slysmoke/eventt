package org.eventt.features.orders

import org.eventt.core.database.StaticDataDao
import org.eventt.core.model.eveOutbidPrice
import org.eventt.core.model.eveUndercutPrice

/**
 * How a sell beat price avoids landing on the top buy order — when the cheapest competing sell sits
 * a tick or two above the best bid, a plain undercut pastes a price that gets bought out instantly.
 */
enum class SellGuardMode {
    /** Old behavior: undercut the cheapest sell no matter where it lands. */
    OFF,

    /** Treat sells inside the best buy + [SellGuard.ignoreTicks] zone as nonexistent, and floor there. */
    IGNORE,
}

/**
 * The final sell price for [mode]: undercut [undercutTarget] by [undercutTicks] ticks, or keep
 * [ownPrice] when there is nothing to beat. IGNORE drops every same-station sell sitting inside the
 * best buy + [ignoreTicks] zone ([stationSells]) and beats the cheapest sell above it instead; the
 * result is always floored at the zone line, own-price fallback included. A null [bestBuy] means
 * there is nothing to guard against, so the result is null-safe old behavior. Null when both
 * [undercutTarget] and [ownPrice] are absent (nothing to price).
 */
fun guardedSellPrice(
    ownPrice: Double?,
    undercutTarget: Double?,
    bestBuy: Double?,
    stationSells: List<Double>,
    undercutTicks: Int,
    mode: SellGuardMode,
    ignoreTicks: Int,
): Double? {
    val raw = undercutTarget?.let { eveUndercutPrice(it, undercutTicks) } ?: ownPrice
    if (mode == SellGuardMode.OFF || bestBuy == null) return raw
    val zone = eveOutbidPrice(bestBuy, ignoreTicks)
    val competitor = stationSells.firstOrNull { it > zone } ?: undercutTarget?.takeIf { it > zone }
    val beat = competitor?.let { eveUndercutPrice(it, undercutTicks) } ?: ownPrice ?: zone
    return maxOf(beat, zone)
}

/** Whether this sell order's naive (unguarded) beat price would land on the best buy order. */
fun dangerousSellPrice(
    ownPrice: Double,
    undercutTarget: Double?,
    bestBuy: Double?,
    undercutTicks: Int,
): Boolean {
    if (bestBuy == null) return false
    val raw = undercutTarget?.let { eveUndercutPrice(it, undercutTicks) } ?: ownPrice
    return raw <= bestBuy
}

/**
 * Orders-side sell guard: mode + the zone width in ticks, persisted in the settings table. Reads
 * are cached after the first access because [guardedSellPrice] runs on the hotkey path and must not
 * touch the DB.
 */
object SellGuard {
    private const val MODE_SETTING = "orders.sell_guard_mode"
    private const val IGNORE_SETTING = "orders.sell_guard_ignore_ticks"

    val CHOICES = listOf(1, 2, 3, 5, 10)

    @Volatile
    private var cachedMode: SellGuardMode? = null

    @Volatile
    private var cachedIgnore: Int? = null

    var mode: SellGuardMode
        get() =
            cachedMode
                ?: (
                    runCatching { SellGuardMode.valueOf(StaticDataDao.getSetting(MODE_SETTING) ?: "") }
                        .getOrDefault(SellGuardMode.OFF)
                ).also { cachedMode = it }
        set(value) {
            cachedMode = value
            StaticDataDao.setSetting(MODE_SETTING, value.name)
        }

    var ignoreTicks: Int
        get() =
            cachedIgnore
                ?: (runCatching { StaticDataDao.getSetting(IGNORE_SETTING) }.getOrNull()?.toIntOrNull()?.coerceAtLeast(1) ?: 1)
                    .also { cachedIgnore = it }
        set(value) {
            val v = value.coerceAtLeast(1)
            cachedIgnore = v
            StaticDataDao.setSetting(IGNORE_SETTING, v.toString())
        }

    /** Reload both from the DB — the settings screen writes through here to refresh the cache. */
    fun refresh() {
        cachedMode = null
        cachedIgnore = null
    }
}
