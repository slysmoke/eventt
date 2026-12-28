package org.eventt.features.market

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.eventt.core.esi.EsiClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class MaterialsInvestmentQueueTest {
    @BeforeEach
    fun setUp() {
        mockkObject(EsiClient)
        every { EsiClient.openMarketWindow(any(), any()) } returns Unit
    }

    @AfterEach
    fun tearDown() {
        MaterialsInvestmentQueue.clear()
        MaterialsInvestmentQueue.copyVolume = true
        unmockkObject(EsiClient)
    }

    private fun item(
        typeId: Int,
        typeName: String,
    ) = PendingMaterialItem(charId = 1, typeId = typeId, typeName = typeName, price = 10.0, qty = 100)

    @Test
    fun `processPrevious steps back through the price and volume phases and wraps`() {
        MaterialsInvestmentQueue.copyVolume = true
        MaterialsInvestmentQueue.update(listOf(item(1, "A"), item(2, "B")))

        MaterialsInvestmentQueue.processNext() // A, PRICE
        MaterialsInvestmentQueue.processNext() // A, VOLUME
        MaterialsInvestmentQueue.processNext() // B, PRICE -> pending B, VOLUME

        MaterialsInvestmentQueue.processPrevious() // steps back to A, VOLUME
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 1
        MaterialsInvestmentQueue.currentPosition shouldBe 2 // pending B, PRICE

        MaterialsInvestmentQueue.processPrevious() // steps back to A, PRICE
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 1
        MaterialsInvestmentQueue.currentPosition shouldBe 1 // pending A, VOLUME

        MaterialsInvestmentQueue.processPrevious() // wraps to B, VOLUME
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 2
    }

    @Test
    fun `processPrevious on a fresh queue enters the tail item's price step`() {
        MaterialsInvestmentQueue.update(listOf(item(1, "A"), item(2, "B")))

        MaterialsInvestmentQueue.processPrevious()
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 2
        MaterialsInvestmentQueue.currentPosition shouldBe 2

        MaterialsInvestmentQueue.processNext() // tail item's volume, then wraps
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 2
        MaterialsInvestmentQueue.currentPosition shouldBe 1
    }

    @Test
    fun `with copyVolume off, processPrevious enters the tail and walks back item by item`() {
        MaterialsInvestmentQueue.copyVolume = false
        MaterialsInvestmentQueue.update(listOf(item(1, "A"), item(2, "B"), item(3, "C")))

        MaterialsInvestmentQueue.processPrevious() // fresh -> tail C, pending A
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 3
        MaterialsInvestmentQueue.currentPosition shouldBe 1

        MaterialsInvestmentQueue.processPrevious() // back to B
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 2

        MaterialsInvestmentQueue.processPrevious() // back to A
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 1

        MaterialsInvestmentQueue.processPrevious() // wraps to C
        MaterialsInvestmentQueue.currentTypeId.value shouldBe 3
    }

    @Test
    fun `processPrevious on an empty queue does nothing`() {
        MaterialsInvestmentQueue.processPrevious()

        MaterialsInvestmentQueue.currentTypeId.value shouldBe null
    }
}
