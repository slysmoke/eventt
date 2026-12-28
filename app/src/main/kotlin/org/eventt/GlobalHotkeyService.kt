package org.eventt

import org.eventt.core.database.StaticDataDao
import org.eventt.core.model.HotkeyBindings
import org.eventt.core.model.HotkeyCombo
import org.eventt.features.market.InterRegionQueue
import org.eventt.features.market.MarketAnalysisRouter
import org.eventt.features.market.MaterialsInvestmentQueue
import org.eventt.features.market.StationTradingQueue
import org.eventt.features.orders.PendingOrdersQueue
import org.eventt.features.overlay.OverlayController
import org.eventt.hotkey.HotkeyBackend
import org.eventt.hotkey.HotkeyKey
import org.eventt.hotkey.HotkeySupport
import org.eventt.ui.AppScreen

/**
 * Registers three process-wide hotkeys so they work even when EVE Night Trade Tools is not the
 * focused window: Ctrl+Z cycles the order/trade queue forward, Ctrl+X cycles it backward, Ctrl+M
 * opens the Trade Calc overlay at the cursor.
 *
 * For each key, tries [HotkeySupport.candidates] in order (platform/session-appropriate native
 * backends - JNA calls on Windows/macOS/X11, D-Bus xdg-desktop-portal on Wayland) and keeps
 * whichever one first grabs it successfully. The keys are registered independently — a fresh
 * backend instance per key — since one backend instance only ever grabs one hotkey.
 *
 * The queue keys are only grabbed while the visible screen has a queue to cycle (Orders, Market
 * Analysis); on every other screen they are released so the system sees them as ordinary keys.
 */
object GlobalHotkeyService {
    var isRegistered: Boolean = false
        private set
    var isPrevQueueHotkeyRegistered: Boolean = false
        private set
    var isOverlayHotkeyRegistered: Boolean = false
        private set

    // Every visited screen stays mounted in the background (see ScreenContent in EventtApp.kt),
    // so both Orders and Analysis can be actively refreshing their own queues at once. This tracks
    // which screen tab is actually on-screen right now, so Ctrl+Z acts on the one the user is
    // looking at rather than whichever queue happened to update most recently in the background,
    // and lets the queue hotkeys be unregistered on screens where cycling doesn't apply.
    // EventtApp reports every tab change through [onScreenChanged].
    @Volatile var activeScreen: AppScreen = AppScreen.DASHBOARD
        private set

    private val lock = Any()

    private var queueBackend: HotkeyBackend? = null
    private var prevQueueBackend: HotkeyBackend? = null
    private var overlayBackend: HotkeyBackend? = null

    private fun supportsQueueCycling(screen: AppScreen): Boolean = screen == AppScreen.ORDERS || screen == AppScreen.ANALYSIS

    private fun onQueueTrigger() {
        when (activeScreen) {
            AppScreen.ANALYSIS -> {
                when (MarketAnalysisRouter.activeTab) {
                    0 -> StationTradingQueue.processNext()
                    1 -> InterRegionQueue.processNext()
                    else -> MaterialsInvestmentQueue.processNext()
                }
            }

            AppScreen.ORDERS -> {
                PendingOrdersQueue.processNext()
            }

            else -> {
                Unit
            }
        }
    }

    private fun onPrevQueueTrigger() {
        when (activeScreen) {
            AppScreen.ANALYSIS -> {
                when (MarketAnalysisRouter.activeTab) {
                    0 -> StationTradingQueue.processPrevious()
                    1 -> InterRegionQueue.processPrevious()
                    else -> MaterialsInvestmentQueue.processPrevious()
                }
            }

            AppScreen.ORDERS -> {
                PendingOrdersQueue.processPrevious()
            }

            else -> {
                Unit
            }
        }
    }

    fun start() {
        synchronized(lock) {
            val queueKey = queueKey()
            val prevQueueKey = prevQueueKey()
            val overlayKey = overlayKey()
            HotkeyBindings.publishLabels(queue = queueKey.label, queuePrev = prevQueueKey.label, overlay = overlayKey.label)

            overlayBackend = registerFirst(overlayKey, OverlayController::openAtMouse)
            isOverlayHotkeyRegistered = overlayBackend != null

            if (supportsQueueCycling(activeScreen)) registerQueueHotkeys()
        }
    }

    /** Screen tab changed: grab the queue keys on queue screens, release them everywhere else. */
    fun onScreenChanged(screen: AppScreen) {
        synchronized(lock) {
            activeScreen = screen
            if (supportsQueueCycling(screen)) {
                registerQueueHotkeys()
            } else {
                unregisterQueueHotkeys()
            }
        }
    }

    private fun registerQueueHotkeys() {
        if (queueBackend != null || prevQueueBackend != null) return
        queueBackend = registerFirst(queueKey(), ::onQueueTrigger)
        isRegistered = queueBackend != null
        prevQueueBackend = registerFirst(prevQueueKey(), ::onPrevQueueTrigger)
        isPrevQueueHotkeyRegistered = prevQueueBackend != null
    }

    private fun unregisterQueueHotkeys() {
        queueBackend?.stop()
        queueBackend = null
        isRegistered = false
        prevQueueBackend?.stop()
        prevQueueBackend = null
        isPrevQueueHotkeyRegistered = false
    }

    /** Re-reads the configured letters and re-registers all hotkeys. Called from Settings. */
    fun restart() {
        synchronized(lock) {
            stop()
            start()
        }
    }

    private fun queueKey(): HotkeyKey =
        HotkeyKey.fromCombo(
            HotkeyCombo.parse(readSetting(HotkeyBindings.QUEUE_KEY_SETTING)) ?: HotkeyCombo.QUEUE_DEFAULT,
            id = 1,
        )

    private fun prevQueueKey(): HotkeyKey =
        HotkeyKey.fromCombo(
            HotkeyCombo.parse(readSetting(HotkeyBindings.QUEUE_PREV_KEY_SETTING)) ?: HotkeyCombo.QUEUE_PREV_DEFAULT,
            id = 3,
        )

    private fun overlayKey(): HotkeyKey =
        HotkeyKey.fromCombo(
            HotkeyCombo.parse(readSetting(HotkeyBindings.OVERLAY_KEY_SETTING)) ?: HotkeyCombo.OVERLAY_DEFAULT,
            id = 2,
        )

    private fun readSetting(key: String): String? = runCatching { StaticDataDao.getSetting(key) }.getOrNull()

    private fun registerFirst(
        key: HotkeyKey,
        onTrigger: () -> Unit,
    ): HotkeyBackend? {
        for (candidate in HotkeySupport.candidates()) {
            val ok =
                try {
                    candidate.start(key, onTrigger)
                } catch (e: Throwable) {
                    println("[Hotkey] ${candidate::class.simpleName} (${key.label}) failed: ${e::class.simpleName}: ${e.message}")
                    false
                }
            if (ok) return candidate
        }
        println("[Hotkey] Could not register ${key.label} with any available backend.")
        return null
    }

    fun stop() {
        synchronized(lock) {
            unregisterQueueHotkeys()
            overlayBackend?.stop()
            overlayBackend = null
            isOverlayHotkeyRegistered = false
        }
    }
}
