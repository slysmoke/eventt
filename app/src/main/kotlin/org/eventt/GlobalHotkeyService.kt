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
    // looking at rather than whichever queue happened to update most recently in the background.
    // EventtApp updates this whenever the selected tab changes.
    @Volatile var activeScreen: AppScreen = AppScreen.ORDERS

    private var queueBackend: HotkeyBackend? = null
    private var prevQueueBackend: HotkeyBackend? = null
    private var overlayBackend: HotkeyBackend? = null

    fun start() {
        val onQueueTrigger: () -> Unit = {
            when (activeScreen) {
                AppScreen.ANALYSIS -> {
                    when (MarketAnalysisRouter.activeTab) {
                        0 -> StationTradingQueue.processNext()
                        1 -> InterRegionQueue.processNext()
                        else -> MaterialsInvestmentQueue.processNext()
                    }
                }

                else -> {
                    PendingOrdersQueue.processNext()
                }
            }
        }
        val onPrevQueueTrigger: () -> Unit = {
            when (activeScreen) {
                AppScreen.ANALYSIS -> {
                    when (MarketAnalysisRouter.activeTab) {
                        0 -> StationTradingQueue.processPrevious()
                        1 -> InterRegionQueue.processPrevious()
                        else -> MaterialsInvestmentQueue.processPrevious()
                    }
                }

                else -> {
                    PendingOrdersQueue.processPrevious()
                }
            }
        }

        val queueKey =
            HotkeyKey.fromCombo(
                HotkeyCombo.parse(readSetting(HotkeyBindings.QUEUE_KEY_SETTING)) ?: HotkeyCombo.QUEUE_DEFAULT,
                id = 1,
            )
        val prevQueueKey =
            HotkeyKey.fromCombo(
                HotkeyCombo.parse(readSetting(HotkeyBindings.QUEUE_PREV_KEY_SETTING)) ?: HotkeyCombo.QUEUE_PREV_DEFAULT,
                id = 3,
            )
        val overlayKey =
            HotkeyKey.fromCombo(
                HotkeyCombo.parse(readSetting(HotkeyBindings.OVERLAY_KEY_SETTING)) ?: HotkeyCombo.OVERLAY_DEFAULT,
                id = 2,
            )
        HotkeyBindings.publishLabels(queue = queueKey.label, queuePrev = prevQueueKey.label, overlay = overlayKey.label)

        queueBackend = registerFirst(queueKey, onQueueTrigger)
        isRegistered = queueBackend != null

        prevQueueBackend = registerFirst(prevQueueKey, onPrevQueueTrigger)
        isPrevQueueHotkeyRegistered = prevQueueBackend != null

        overlayBackend = registerFirst(overlayKey, OverlayController::openAtMouse)
        isOverlayHotkeyRegistered = overlayBackend != null
    }

    /** Re-reads the configured letters and re-registers all hotkeys. Called from Settings. */
    fun restart() {
        stop()
        start()
    }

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
        queueBackend?.stop()
        queueBackend = null
        isRegistered = false
        prevQueueBackend?.stop()
        prevQueueBackend = null
        isPrevQueueHotkeyRegistered = false
        overlayBackend?.stop()
        overlayBackend = null
        isOverlayHotkeyRegistered = false
    }
}
