package org.eventt.features.market

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.eventt.core.model.MarketHistoryModel
import org.junit.jupiter.api.Test
import java.time.LocalDate

private fun row(
    daysAgo: Long,
    price: Double,
) = MarketHistoryModel(
    typeId = 1,
    regionId = 1,
    date = LocalDate.now().minusDays(daysAgo).toString(),
    average = price,
    volume = 100,
    orderCount = 1,
    highest = price,
    lowest = price,
)

class BacktestDipStrategyTest {
    @Test
    fun `not enough history returns null instead of a misleading result`() {
        val history = (0..10L).map { row(it, 10.0) }

        backtestDipStrategy(history, lookbackDays = 90, minDiscountPct = 5.0) shouldBe null
    }

    @Test
    fun `a dip that keeps falling then fully recovers backtests as profitable with a real tracked drawdown`() {
        // 30 flat days at 10 (the trailing-average baseline), then it keeps falling -- 10 days at 7,
        // 10 more at 5 -- buying all the way down, then recovers to 12 by the end. The early lots
        // bought at 7 are genuinely underwater once price reaches 5, before the recovery erases it.
        val flat = (60 downTo 31).map { row(it.toLong(), 10.0) }
        val fallStep1 = (30 downTo 21).map { row(it.toLong(), 7.0) }
        val fallStep2 = (20 downTo 11).map { row(it.toLong(), 5.0) }
        val recovery = (10 downTo 0).map { row(it.toLong(), 12.0) }

        val result = backtestDipStrategy(flat + fallStep1 + fallStep2 + recovery, lookbackDays = 30, minDiscountPct = 5.0)

        result shouldNotBe null
        result!!.buySignals shouldBe (fallStep1.size + fallStep2.size)
        // Bought in on the way down at 7 and 5, ended at 12 -- comfortably profitable overall.
        (result.pnlPct > 50.0) shouldBe true
        // But the lots bought at 7 were genuinely underwater once price fell further to 5.
        (result.worstDrawdownPct < -5.0) shouldBe true
    }

    @Test
    fun `round-trip fees come off the backtest result`() {
        // Buy once at 5 (a 50% dip under a flat 10 baseline), mark at 10 on the last day.
        val history = (40 downTo 11).map { row(it.toLong(), 10.0) } + listOf(row(10, 5.0)) + (9 downTo 0).map { row(it.toLong(), 10.0) }
        val noFees = backtestDipStrategy(history, lookbackDays = 30, minDiscountPct = 40.0)!!
        val withFees = backtestDipStrategy(history, 30, 40.0, MaterialFees(8.0, 3.0))!!

        noFees.pnlPct shouldBe (100.0 plusOrMinus 1e-9)
        // 1/1.03 units per ISK, marked at 10 * 0.89: 0.89 * 2 / 1.03 - 1
        withFees.pnlPct shouldBe ((0.89 * 2 / 1.03 - 1) * 100 plusOrMinus 1e-9)
    }

    @Test
    fun `take-profit sells recycle capital through repeated dips`() {
        // Flat 10 baseline, then two dips to 8 each followed by a recovery to 10.
        val prices = List(30) { 10.0 } + listOf(8.0) + List(5) { 10.0 } + listOf(8.0) + List(5) { 10.0 }
        val history = prices.mapIndexed { i, p -> row((prices.size - 1 - i).toLong(), p) }

        val hold = backtestDipStrategy(history, lookbackDays = 30, minDiscountPct = 15.0)!!
        val swing = backtestDipStrategy(history, lookbackDays = 30, minDiscountPct = 15.0, takeProfitPct = 5.0)!!

        hold.roundTrips shouldBe 0
        hold.pnlPct shouldBe (25.0 plusOrMinus 1e-9) // two lots at 8, both marked at 10
        swing.roundTrips shouldBe 2
        // Same 1M re-used twice at +25% each, vs 1M peak capital.
        swing.pnlPct shouldBe (50.0 plusOrMinus 1e-9)
    }

    @Test
    fun `the z sell exit closes the position when the price swings a typical move above its VWAP`() {
        // One buy at 8 under a flat 10, one day at 11 (z far above +1), then back to 10.
        val prices = List(30) { 10.0 } + listOf(8.0, 10.0, 10.0, 11.0) + List(5) { 10.0 }
        val history = prices.mapIndexed { i, p -> row((prices.size - 1 - i).toLong(), p) }

        val hold = backtestDipStrategy(history, lookbackDays = 30, minDiscountPct = 15.0)!!
        val zExit = backtestDipStrategy(history, lookbackDays = 30, minDiscountPct = 15.0, sellAtZ = 1.0)!!

        hold.roundTrips shouldBe 0
        zExit.roundTrips shouldBe 1
        zExit.pnlPct shouldBe (37.5 plusOrMinus 1e-9) // bought at 8, sold at 11
    }

    @Test
    fun `max z stops buying once the dip has become the usual price`() {
        // Drops from 20 to ~10 and stays: still 15% under the 60-day average for weeks, but after
        // the 28-day VWAP catches up the z-score hovers around 0, so a -0.5 cap stops the buying.
        val prices = List(60) { 20.0 } + List(40) { if (it % 2 == 0) 10.5 else 9.5 }
        val history = prices.mapIndexed { i, p -> row((prices.size - 1 - i).toLong(), p) }

        val open = backtestDipStrategy(history, lookbackDays = 60, minDiscountPct = 15.0)!!
        val capped = backtestDipStrategy(history, lookbackDays = 60, minDiscountPct = 15.0, maxZ = -0.5)!!

        open.buySignals shouldBe 40
        (capped.buySignals in 1 until 40) shouldBe true
    }

    @Test
    fun `the window is calendar days, so sparse old trades don't make a flat price look like a dip`() {
        // A thin item: one trade every 10 days at 20 long ago, then two flat months at 10. Counting
        // 30 rows instead of 30 days pulled the old 20s into the window and saw a 50 % "dip".
        val old = (300 downTo 100 step 10).map { row(it.toLong(), 20.0) }
        val recent = (60 downTo 0).map { row(it.toLong(), 10.0) }

        backtestDipStrategy(old + recent, lookbackDays = 30, minDiscountPct = 5.0) shouldBe null
    }
}
