package org.eventt.features.overlay

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import org.eventt.core.database.DatabaseManager
import org.eventt.core.model.eveUndercutPrice
import org.eventt.features.orders.SellGuardMode
import org.eventt.ui.theme.DarkColorScheme
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.io.File
import java.util.prefs.Preferences
import javax.imageio.ImageIO

@OptIn(ExperimentalTestApi::class)
class TradeCalcTest {
    companion object {
        // position() reads the undercut-ticks setting: never from the real app database.
        @BeforeAll
        @JvmStatic
        fun setUp() {
            DatabaseManager.close()
            DatabaseManager.initialize(":memory:")
        }
    }

    private val fees = Fees(broker = 0.03, tax = 0.08)

    @Test
    fun `a flip pays broker on both orders and tax on the sell`() {
        val f = flip(sell = 120.0, buy = 100.0, fees)
        f.profit shouldBe (120 * 0.89 - 103.0 plusOrMinus 1e-9)
        f.marginPct shouldBe (3.8 / 120 * 100 plusOrMinus 1e-9)
        f.roiPct shouldBe (3.8 / 103 * 100 plusOrMinus 1e-9)
    }

    @Test
    fun `a position breaks even after fees and compares relisting with dumping`() {
        val p = position(cost = 100.0, sell = 120.0, buy = 110.0, fees)
        p.breakEvenOrder shouldBe (100 / 0.89 plusOrMinus 1e-9)
        p.breakEvenInstant shouldBe (100 / 0.92 plusOrMinus 1e-9)
        p.relist!! shouldBe (eveUndercutPrice(120.0) * 0.89 - 100 plusOrMinus 1e-9)
        p.dump!! shouldBe (110 * 0.92 - 100 plusOrMinus 1e-9)
        position(100.0, sell = null, buy = null, fees).relist shouldBe null
    }

    @Test
    fun `wall average takes the closest depth share of orders`() {
        val book = (1..20).map { it.toDouble() to 10L }
        avgTopPrice(book, cheapestFirst = true, depthPct = 5) shouldBe 1.0
        avgTopPrice(book, cheapestFirst = true, depthPct = 10) shouldBe 1.5
        avgTopPrice(book, cheapestFirst = false, depthPct = 10) shouldBe 19.5
    }

    @Test
    fun `the sell box guards a book quote against the buy side but never a copied row`() {
        val settings = CalcSettings(sellGuardMode = SellGuardMode.IGNORE)
        val sellBook = listOf(100.0 to 5L, 101.5 to 9L)
        val lookupSell = Quote(100.0, "Jita", PriceSource.LOOKUP, sellBook)
        val lookupBuy = Quote(99.99, "Jita", PriceSource.LOOKUP, listOf(99.99 to 10L))
        // The 99.9 undercut would land on the 99.99 buy: the 100.0 sell is inside the zone, so beat 101.5.
        sellBeatPrice(lookupSell, lookupBuy, settings) should (101.4 plusOrMinus 1e-9)
        // A manually copied row has no paired book: old behavior even with the guard on.
        val clipSell = Quote(100.0, "", PriceSource.CLIPBOARD, listOf(100.0 to 5L))
        val clipBuy = Quote(99.99, "", PriceSource.CLIPBOARD, listOf(99.99 to 10L))
        sellBeatPrice(clipSell, clipBuy, settings) should (99.9 plusOrMinus 1e-9)
        // No buy quote at all: nothing to guard against.
        sellBeatPrice(lookupSell, null, settings) should (99.9 plusOrMinus 1e-9)
        // Guard off: unchanged plain undercut even for a book pair.
        sellBeatPrice(lookupSell, lookupBuy, CalcSettings()) should (99.9 plusOrMinus 1e-9)
    }

    @Test
    fun `overlay sell guard settings round-trip through the prefs node`() {
        val prefs = Preferences.userRoot().node("org/eve/trader/overlay")
        try {
            CalcSettings(sellGuardMode = SellGuardMode.IGNORE, sellGuardIgnoreTicks = 5).save(prefs)
            val loaded = CalcSettings.load(prefs)
            loaded.sellGuardMode shouldBe SellGuardMode.IGNORE
            loaded.sellGuardIgnoreTicks shouldBe 5
            // A corrupt stored mode falls back to the old behavior, not a crash.
            prefs.put("sellGuardMode", "GARBAGE")
            CalcSettings.load(prefs).sellGuardMode shouldBe SellGuardMode.OFF
        } finally {
            prefs.remove("sellGuardMode")
            prefs.remove("sellGuardIgnoreTicks")
        }
    }

    // Stands in for MarketLogBookRow — scopeRows only reads jumps.
    private data class Row(
        val jumps: Int,
    )

    @Test
    fun `book scope keeps the whole region or only the orders in your system`() {
        val near = Row(jumps = 0)
        val far = Row(jumps = 2)
        val rows = listOf(near, far)
        scopeRows(rows, BookScope.REGION, isGlobalMarket = false) { it.jumps } shouldBe rows
        scopeRows(rows, BookScope.SYSTEM, isGlobalMarket = false) { it.jumps } shouldBe listOf(near)
        // No orders in your system: the whole region is shown instead.
        scopeRows(listOf(far), BookScope.SYSTEM, isGlobalMarket = false) { it.jumps } shouldBe listOf(far)
        // PLEX trades on one global market, so the scope never filters it.
        scopeRows(rows, BookScope.SYSTEM, isGlobalMarket = true) { it.jumps } shouldBe rows
    }

    // Writes PNGs to build/trade-calc-screens/ for a look without launching the app.
    @Test
    fun `the calc renders quotes, flip, position, depth and settings`() {
        val sellBook = listOf(5_420_000.0 to 12L, 5_430_000.0 to 40L, 5_600_000.0 to 200L)
        val buyBook = listOf(4_910_000.0 to 30L, 4_800_000.0 to 120L)
        val station = "Jita IV - Moon 4 - Caldari Navy Assembly Plant"
        val settings = CalcSettings(units = "50", autoCopy = AutoCopy.SELL)
        val out = File("build/trade-calc-screens").apply { mkdirs() }
        runDesktopComposeUiTest(420, 760) {
            setContent {
                MaterialTheme(colorScheme = DarkColorScheme) {
                    Surface {
                        TradeCalcBody(
                            sell = Quote(5_420_000.0, station, PriceSource.FILE, sellBook),
                            buy = Quote(4_910_000.0, station, PriceSource.FILE, buyBook),
                            fees = fees,
                            holding = Holding(qty = 120, avgCost = 4_700_000.0),
                            itemKnown = true,
                            manifest = Manifest(1.25e9, 7, listOf("Odd Thing")),
                            settings = settings,
                            onSettings = {},
                            onSetSell = {},
                            onSetBuy = {},
                            onCopy = {},
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText("FIFO", substring = true).assertExists()
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(out, "trade-calc.png"))
        }
        runDesktopComposeUiTest(420, 520) {
            setContent {
                MaterialTheme(colorScheme = DarkColorScheme) {
                    Surface { CalcSettingsPanel(settings.copy(costMode = CostMode.MANUAL, manualCost = "4700000"), fees) {} }
                }
            }
            waitForIdle()
            onNodeWithText("4 700 000").assertExists()
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(out, "trade-calc-settings.png"))
        }
    }
}
