package com.example.billing

import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

@Entity
@Table(name = "invoices")
class Invoice(
    @Id val id: UUID = UUID.randomUUID(),
    val orderId: UUID,
    val amount: BigDecimal,
    val dueDate: LocalDate,
    @Enumerated(EnumType.STRING) var status: InvoiceStatus = InvoiceStatus.ISSUED,
)

enum class InvoiceStatus { ISSUED, PAID, OVERDUE, VOID }
