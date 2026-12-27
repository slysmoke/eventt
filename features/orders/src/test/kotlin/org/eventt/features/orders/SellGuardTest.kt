package org.eventt.features.orders

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.eventt.core.model.eveSigFigStep
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

class SellGuardTest {
    // The reported trap: cheapest sell 100.0, best buy 99.99 — a one-tick undercut lands on 99.9,
    // at or under the buy order, and the unit is bought out instantly.
    private fun guarded(
        own: Double?,
        target: Double?,
        bestBuy: Double?,
        ladder: List<Double>,
        mode: SellGuardMode,
        undercut: Int = 1,
        ignore: Int = 1,
    ) = guardedSellPrice(own, target, bestBuy, ladder, undercut, mode, ignore)

    private infix fun Double?.approximately(expected: Double?) {
        if (expected == null) this shouldBe null else this should (expected plusOrMinus 1e-9)
    }

    @Test
    fun `off keeps the plain undercut even when it lands on the buy order`() {
        guarded(own = 101.0, target = 100.0, bestBuy = 99.99, ladder = listOf(100.0), mode = SellGuardMode.OFF)
            .approximately(99.9)
    }

    @Test
    fun `a missing best buy leaves the guard at the old behavior`() {
        guarded(own = 101.0, target = 100.0, bestBuy = null, ladder = listOf(100.0), mode = SellGuardMode.IGNORE)
            .approximately(99.9)
    }

    @Test
    fun `ignore skips sells inside the zone and undercuts the cheapest sell above it`() {
        // zone = 99.99 + 1 tick = 100.0; the 100.0 sell sits in it, so beat 101.0 instead.
        guarded(
            own = 102.0,
            target = 100.0,
            bestBuy = 99.99,
            ladder = listOf(100.0, 101.0),
            mode = SellGuardMode.IGNORE,
        ).approximately(100.9)
    }

    @Test
    fun `ignore with the whole ladder in the zone keeps the own price floored at the zone`() {
        // zone = 100.1; own 100.5 is above it and stays; own 100.05 is below and gets floored up.
        guarded(
            own = 100.5,
            target = 100.0,
            bestBuy = 100.0,
            ladder = listOf(100.0, 100.1),
            mode = SellGuardMode.IGNORE,
        ).approximately(100.5)
        guarded(
            own = 100.05,
            target = 100.0,
            bestBuy = 100.0,
            ladder = listOf(100.0, 100.1),
            mode = SellGuardMode.IGNORE,
        ).approximately(100.1)
    }

    @Test
    fun `a large undercut tick count is still floored at the zone`() {
        // 10 ticks under 101.0 is 100.0, below the 100.1 zone line → clamped back up.
        guarded(
            own = 102.0,
            target = 101.0,
            bestBuy = 100.0,
            ladder = listOf(101.0),
            mode = SellGuardMode.IGNORE,
            undercut = 10,
        ).approximately(100.1)
    }

    @Test
    fun `ignore with an empty ladder falls back to the target above the zone or the zone itself`() {
        // Target 101.0 is already above the 100.0 zone: it is still the one to beat.
        guarded(own = null, target = 101.0, bestBuy = 99.99, ladder = emptyList(), mode = SellGuardMode.IGNORE)
            .approximately(100.9)
        // Nothing above the zone and no own price (overlay quotes): the zone line itself.
        guarded(own = null, target = 100.0, bestBuy = 99.99, ladder = emptyList(), mode = SellGuardMode.IGNORE)
            .approximately(100.0)
    }

    @Test
    fun `nothing to beat and no own price yields no price`() {
        guarded(own = null, target = null, bestBuy = null, ladder = emptyList(), mode = SellGuardMode.IGNORE)
            .approximately(null)
    }

    @Test
    fun `ignore keeps the plain undercut when it already clears the buy order`() {
        guarded(own = 110.0, target = 105.0, bestBuy = 99.99, ladder = listOf(105.0), mode = SellGuardMode.IGNORE)
            .approximately(104.9)
    }

    @Test
    fun `tick math uses the sigfig grid of each magnitude`() {
        // 5 420 000 → step 1 000: zone = best buy + 1 tick, and the sell in it is skipped.
        eveSigFigStep(5_419_000.0) shouldBe 1_000.0
        guarded(
            own = 5_450_000.0,
            target = 5_420_000.0,
            bestBuy = 5_419_000.0,
            ladder = listOf(5_420_000.0, 5_450_000.0),
            mode = SellGuardMode.IGNORE,
        ).approximately(5_449_000.0)
    }

    // ── dangerousSellPrice ──────────────────────────────────────────────────

    @Test
    fun `a beat price landing on the buy order is dangerous, one clearing it is not`() {
        dangerousSellPrice(ownPrice = 101.0, undercutTarget = 100.0, bestBuy = 99.99, undercutTicks = 1) shouldBe true
        dangerousSellPrice(ownPrice = 110.0, undercutTarget = 105.0, bestBuy = 99.99, undercutTicks = 1) shouldBe false
        // Wide undercut steps reach into the buy even when one tick would not.
        dangerousSellPrice(ownPrice = 110.0, undercutTarget = 100.5, bestBuy = 99.99, undercutTicks = 10) shouldBe true
    }

    @Test
    fun `without a competitor the own price decides, and without a buy nothing is dangerous`() {
        // An order already sitting at or under the buy is dangerous with nothing to beat.
        dangerousSellPrice(ownPrice = 99.99, undercutTarget = null, bestBuy = 99.99, undercutTicks = 1) shouldBe true
        dangerousSellPrice(ownPrice = 101.0, undercutTarget = null, bestBuy = 99.99, undercutTicks = 1) shouldBe false
        dangerousSellPrice(ownPrice = 50.0, undercutTarget = 100.0, bestBuy = null, undercutTicks = 1) shouldBe false
    }

    // ── PendingOrder wiring ─────────────────────────────────────────────────

    @AfterEach
    fun tearDown() {
        unmockkObject(SellGuard)
    }

    private fun sellOrder(
        mode: SellGuardMode,
        ignore: Int = 1,
    ): PendingOrder {
        mockkObject(SellGuard)
        every { SellGuard.mode } returns mode
        every { SellGuard.ignoreTicks } returns ignore
        return PendingOrder(
            charId = 1,
            orderId = 1L,
            typeId = 34,
            typeName = "Tritanium",
            isBuyOrder = false,
            regionId = 10000002,
            ownPrice = 101.0,
            bestCompetingPrice = 100.0,
            bestBuyPrice = 99.99,
            stationSells = listOf(100.0, 101.5),
            isBeaten = true,
        )
    }

    @Test
    fun `priceToSet skips the zone sell and beats the one above it`() {
        // zone = 100.0; the beaten sell 100.0 is in it → undercut 101.5 → 101.4.
        sellOrder(SellGuardMode.IGNORE).priceToSet approximately 101.4
    }

    @Test
    fun `a beaten sell landing on the buy order is flagged dangerous`() {
        sellOrder(SellGuardMode.IGNORE).isDangerous shouldBe true
        sellOrder(SellGuardMode.IGNORE).copy(isBuyOrder = true).isDangerous shouldBe false
        sellOrder(SellGuardMode.IGNORE).copy(bestBuyPrice = 90.0).isDangerous shouldBe false
    }
}
