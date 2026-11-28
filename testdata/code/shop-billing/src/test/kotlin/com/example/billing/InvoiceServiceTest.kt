package com.example.billing

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class InvoiceServiceTest {
    private val invoices = mockk<InvoiceRepository>(relaxed = true)
    private val clock = Clock.fixed(Instant.parse("2026-03-01T10:00:00Z"), ZoneOffset.UTC)
    private val service = InvoiceService(invoices, clock)

    @Test
    fun `issue sets due date in 14 days`() {
        every { invoices.findByOrderId(any()) } returns null
        every { invoices.save(any()) } answers { firstArg() }

        val invoice = service.issue(UUID.randomUUID(), BigDecimal("99.999"))

        assertEquals(LocalDate.parse("2026-03-15"), invoice.dueDate)
        assertEquals(BigDecimal("100.00"), invoice.amount)
    }

    @Test
    fun `issue rejects non-positive amount`() {
        every { invoices.findByOrderId(any()) } returns null
        assertThrows<IllegalArgumentException> { service.issue(UUID.randomUUID(), BigDecimal.ZERO) }
        verify(exactly = 0) { invoices.save(any()) }
    }
}
