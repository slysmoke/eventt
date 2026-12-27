package org.eventt

import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import androidx.compose.ui.window.application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.eventt.app.generated.resources.*
import org.eventt.core.cache.EsiCacheManager
import org.eventt.core.database.AppLanguage
import org.eventt.core.database.DatabaseManager
import org.eventt.core.database.MarketDao
import org.eventt.core.database.NetProxy
import org.eventt.core.http.EveHttpClient
import org.eventt.core.marketlogs.MarketLogWatcher
import org.eventt.core.model.AppPaths
import org.eventt.core.model.HotkeyBindings
import org.eventt.core.model.stringBlocking
import org.eventt.core.nostr.Nip11Service
import org.eventt.core.nostr.NostrIdentityService
import org.eventt.core.nostr.NostrRelayManager
import org.eventt.features.assets.AssetWatchService
import org.eventt.features.contracts.ContractWatchService
import org.eventt.features.dashboard.LeaderboardPublisher
import org.eventt.features.market.A4eHistorySync
import org.eventt.features.orders.MarketWatchService
import org.eventt.features.orders.PendingOrdersQueue
import org.eventt.features.overlay.StreamOverlayServer
import org.eventt.features.p2pmarket.BitcoinBlocks
import org.eventt.features.p2pmarket.GiveawayAutomation
import org.eventt.notify.TrayNotifier
import org.eventt.ui.EventtApp
import org.eventt.update.UpdateChecker
import org.jetbrains.compose.resources.painterResource
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDate
import java.util.prefs.Preferences
import javax.swing.JOptionPane
import kotlin.system.exitProcess

// Held for the process lifetime once acquired; released automatically when the JVM exits.
private var singleInstanceLock: RandomAccessFile? = null

// One SQLite file under WAL mode expects a single writer process — a second instance racing
// the first would risk SQLITE_BUSY/corruption, not just a confusing duplicate window.
private fun acquireSingleInstanceLockOrExit() {
    val lockFile = File(AppPaths.appDataDir, "app.lock")
    val raf = RandomAccessFile(lockFile, "rw")
    if (raf.channel.tryLock() == null) {
        raf.close()
        JOptionPane.showMessageDialog(
            null,
            stringBlocking(Res.string.already_running_msg),
            stringBlocking(Res.string.already_running_title),
            JOptionPane.WARNING_MESSAGE,
        )
        exitProcess(1)
    }
    singleInstanceLock = raf
}

private const val ESI_HISTORY_MONTHS = 14L

// Same Preferences store the Trade Calc overlay keeps its position in.
private val mainWindowPrefs = Preferences.userRoot().node("org/eve/trader/main")

/** Last saved size/position/maximized state; falls back to centered 1200×800 when unknown or off-screen. */
private fun restoredMainWindowState(): WindowState {
    val w = mainWindowPrefs.getInt("w", 1200)
    val h = mainWindowPrefs.getInt("h", 800)
    val x = mainWindowPrefs.getInt("x", Int.MIN_VALUE)
    val y = mainWindowPrefs.getInt("y", Int.MIN_VALUE)
    // A monitor unplugged since last run would otherwise open the window somewhere unreachable.
    val onScreen =
        x != Int.MIN_VALUE &&
            GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.any {
                it.defaultConfiguration.bounds.intersects(Rectangle(x, y, w, h))
            }
    return WindowState(
        placement = if (mainWindowPrefs.getBoolean("maximized", false)) WindowPlacement.Maximized else WindowPlacement.Floating,
        position = if (onScreen) WindowPosition(x.dp, y.dp) else WindowPosition.PlatformDefault,
        size = DpSize(w.dp, h.dp),
    )
}

private fun saveMainWindowState(state: WindowState) {
    mainWindowPrefs.putBoolean("maximized", state.placement == WindowPlacement.Maximized)
    // While maximized, size/position are the maximized ones — keep the last floating bounds instead.
    if (state.placement != WindowPlacement.Floating) return
    mainWindowPrefs.putInt(
        "w",
        state.size.width.value
            .toInt(),
    )
    mainWindowPrefs.putInt(
        "h",
        state.size.height.value
            .toInt(),
    )
    val pos = state.position
    if (pos is WindowPosition.Absolute) {
        mainWindowPrefs.putInt("x", pos.x.value.toInt())
        mainWindowPrefs.putInt("y", pos.y.value.toInt())
    }
}

fun main() {
    // Linux/XWayland (seen on Hyprland + NVIDIA): with vsync on, skiko's shared frame loop blocks
    // the UI thread in glXSwapBuffers for a window on a hidden workspace, so the Trade Calc
    // overlay on top of the game repaints only seconds late (or on mouse-over). skiko still caps
    // the frame rate without vsync. Must be set before the first window; -D overrides it.
    if (System.getProperty("os.name").startsWith("Linux") && System.getProperty("skiko.vsync.enabled") == null) {
        System.setProperty("skiko.vsync.enabled", "false")
    }

    // ESI requires a User-Agent identifying the app on every request — must be set before
    // any ESI/SSO call, which is why this runs before anything else in main().
    val repoUrl = AppVersion.GITHUB_REPO.takeIf { it.isNotBlank() }?.let { "https://github.com/$it" }
    EveHttpClient.configure(
        "EventNightTradeTools/${AppVersion.NAME}" + (repoUrl?.let { " (+$it)" } ?: ""),
    )

    // Must run before anything touches the DB — a second instance racing the first on the
    // same SQLite file is exactly what this guards against.
    acquireSingleInstanceLockOrExit()

    // One-time pickup of data from the old ~/.eve-trader / ~/.eventt home-dir locations, before
    // anything (DB, token key) reads/writes the new per-OS app-data directory.
    AppPaths.migrateLegacyData()

    // Initialize database BEFORE UI starts — prevents race conditions
    println("[App] Initializing database...")
    try {
        DatabaseManager.initialize()
        println("[App] Database initialized successfully")
        AppLanguage.apply()
        NetProxy.initFromSettings()
        // Cache hygiene while nothing else touches the DB yet: purge long-expired ESI cache rows,
        // then reclaim file space when enough has accumulated (both are cheap no-ops otherwise).
        // These existed but were never wired in — the measured result was a 710MB database where
        // 90% of esi_cache rows were expired junk. VACUUM can take a while on a bloated file, but
        // it runs at most once a week and only when ≥20% of the file is reclaimable.
        EsiCacheManager.cleanupExpired()
        DatabaseManager.vacuumIfNeeded()
    } catch (e: Exception) {
        println("[App] Database init failed: ${e.stackTraceToString()}")
    }

    GlobalHotkeyService.start()
    // Settings saves new hotkey letters, then calls this to re-register without a restart.
    HotkeyBindings.applyChange = GlobalHotkeyService::restart
    // Beaten-order tray notifications: OrdersScreen detects the transition, this supplies the
    // tray (the icon resource and windowing live in the app module, not features:orders).
    PendingOrdersQueue.notifier = TrayNotifier::notify
    // Proxy settings saved in Settings → General rebuild every HTTP client, so they apply without
    // a restart. The relay manager is torn down and reconnected since its websockets are long-lived.
    NetProxy.addListener { EveHttpClient.rebuild() }
    NetProxy.addListener { UpdateChecker.rebuildClient() }
    NetProxy.addListener { Nip11Service.rebuildClient() }
    NetProxy.addListener { NostrRelayManager.restart() }
    NetProxy.addListener { BitcoinBlocks.rebuildClient() }
    // No separate startup wipe: MarketLogWatcher itself consumes (imports, then deletes) any
    // recognized export already sitting in the folder within its first couple of polls after
    // start() — including one written just before a restart, before it had a chance to be
    // processed. A blind delete-on-startup step used to run here and would destroy exactly that
    // file before the watcher ever saw it — a real data-loss bug, not just theoretical.
    MarketLogWatcher.start()
    // Watches every character's order books app-wide: competition snapshots, relist detection,
    // beaten-order notifications — regardless of which tab/character is active.
    MarketWatchService.start()
    // Opt-in background contract refresh + status-change badge — see ContractWatchService.
    ContractWatchService.start()
    // Opt-in background asset refresh — see AssetWatchService.
    AssetWatchService.start()
    NostrRelayManager.start()
    // Opt-in trader leaderboard republish sweep — see LeaderboardPublisher.
    LeaderboardPublisher.start()
    // Organiser's machine only: closes PLEX giveaways on time and publishes the draw.
    GiveawayAutomation.start()
    // Opt-in OBS overlay server — see StreamOverlaySettingsCard's autostart checkbox.
    StreamOverlayServer.startIfAutostartEnabled()
    P2pRequestNotifier.start()
    // ~A year of Adam4EVE per-side fill history for the item chart — weekly files backfill once,
    // then the current week's daily files top it up. See A4eHistorySync.
    A4eHistorySync.start()
    // ESI daily history is never re-fetched past ~1 year, so without this it only grows (it was
    // most of a ~1 GB DB). The item chart's "All" range (450 days) shows these 14 months.
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        runCatching { MarketDao.deleteHistoryBeforeDate(LocalDate.now().minusMonths(ESI_HISTORY_MONTHS).toString(), source = "esi") }
    }
    // Keeps the P2P Market active identity following whichever character (or corp's acting
    // character) is selected in the main nav — there's no separate manual picker for it anymore.
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { NostrIdentityService.followAppCharacterSelection() }

    application {
        val windowState = remember { restoredMainWindowState() }
        Window(
            title = "EVE Night Trade Tools",
            state = windowState,
            icon = painterResource(Res.drawable.icon),
            onCloseRequest = {
                saveMainWindowState(windowState)
                GlobalHotkeyService.stop()
                MarketLogWatcher.stop()
                MarketWatchService.stop()
                A4eHistorySync.stop()
                ContractWatchService.stop()
                AssetWatchService.stop()
                LeaderboardPublisher.stop()
                StreamOverlayServer.stop()
                NostrRelayManager.stop()
                exitApplication()
            },
        ) {
            EventtApp()
        }
    }
}
