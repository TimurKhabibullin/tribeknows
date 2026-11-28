package com.example.billing

import org.springframework.data.jpa.repository.JpaRepository
import java.time.LocalDate
import java.util.UUID

interface InvoiceRepository : JpaRepository<Invoice, UUID> {
    fun findByStatusAndDueDateBefore(status: InvoiceStatus, date: LocalDate): List<Invoice>
    fun findByOrderId(orderId: UUID): Invoice?
}
