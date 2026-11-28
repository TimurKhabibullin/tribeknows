package com.example.billing

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Счета за заказы. Счёт выставляется после оплаты заказа, срок оплаты — 14 дней,
 * просроченные счета помечаются ежедневно в 03:00.
 */
@Service
class InvoiceService(
    private val invoices: InvoiceRepository,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun issue(orderId: UUID, amount: BigDecimal): Invoice {
        invoices.findByOrderId(orderId)?.let { return it }
        require(amount > BigDecimal.ZERO) { "Сумма счёта должна быть положительной" }
        val invoice = Invoice(
            orderId = orderId,
            amount = amount.setScale(2, RoundingMode.HALF_UP),
            dueDate = LocalDate.now(clock).plusDays(PAYMENT_TERM_DAYS),
        )
        log.info("Выставлен счёт {} по заказу {}", invoice.id, orderId)
        return invoices.save(invoice)
    }

    @Transactional
    fun markPaid(id: UUID): Invoice {
        val invoice = invoices.findById(id).orElseThrow { NoSuchElementException("Счёт не найден: $id") }
        check(invoice.status == InvoiceStatus.ISSUED || invoice.status == InvoiceStatus.OVERDUE) {
            "Счёт в статусе ${invoice.status} нельзя оплатить"
        }
        invoice.status = InvoiceStatus.PAID
        return invoice
    }

    @Scheduled(cron = "0 0 3 * * *")
    @Transactional
    fun markOverdue() {
        val overdue = invoices.findByStatusAndDueDateBefore(InvoiceStatus.ISSUED, LocalDate.now(clock))
        overdue.forEach { it.status = InvoiceStatus.OVERDUE }
        if (overdue.isNotEmpty()) log.info("Просрочено счетов: {}", overdue.size)
    }

    fun totalDue(orderIds: Collection<UUID>): BigDecimal =
        orderIds.mapNotNull { invoices.findByOrderId(it) }
            .filter { it.status != InvoiceStatus.PAID && it.status != InvoiceStatus.VOID }
            .fold(BigDecimal.ZERO) { acc, i -> acc + i.amount }

    companion object {
        const val PAYMENT_TERM_DAYS = 14L
    }
}
