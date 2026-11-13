package com.example.orders

import org.springframework.web.bind.annotation.*
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration.Companion.seconds

@JvmInline
value class OrderId(val value: Long)

sealed interface OrderEvent {
    data class Created(val id: OrderId, val total: Money) : OrderEvent
    data object Cancelled : OrderEvent
}

data class Money(val amount: java.math.BigDecimal, val currency: String = "EUR")

fun interface PriceRule {
    fun apply(order: Order): Money
}

enum class Status(val final: Boolean) {
    NEW(false), PAID(false), SHIPPED(true);

    val label: String get() = name.lowercase()
}

@RestController
@RequestMapping("/api/v1/orders")
class OrderController(
    private val service: OrderService,
    private val mapper: OrderMapper,
) {
    @GetMapping("/{id}")
    suspend fun get(@PathVariable id: Long): OrderDto =
        service.find(OrderId(id))?.let(mapper::toDto) ?: throw OrderNotFound(id)

    @PostMapping
    suspend fun create(@RequestBody @Valid request: CreateOrderRequest): OrderDto {
        val order = service.create(request) { rule: PriceRule -> rule.apply(it) }
        return mapper.toDto(order)
    }

    @GetMapping
    fun stream(@RequestParam(required = false) status: Status?): Flow<OrderDto> =
        service.stream(status).map { mapper.toDto(it) }
}

class OrderService(private val repo: OrderRepository, private val clock: java.time.Clock) {
    private val timeout = 5.seconds

    suspend fun find(id: OrderId): Order? = repo.findById(id.value)

    suspend inline fun <reified T : OrderEvent> last(id: OrderId): T? =
        repo.events(id.value).filterIsInstance<T>().lastOrNull()

    fun describe(event: OrderEvent): String = when (event) {
        is OrderEvent.Created if event.total.amount.signum() > 0 -> "created ${event.id.value}"
        is OrderEvent.Created -> "created empty"
        OrderEvent.Cancelled -> "cancelled"
    }

    context(log: Logger)
    fun audit(order: Order) {
        log.info("order ${order.id} at ${clock.instant()}")
    }

    companion object {
        const val MAX_ITEMS = 100
        private val EMPTY = emptyList<Order>()
    }
}

val Order.isLarge: Boolean
    get() = items.size > OrderService.MAX_ITEMS / 2

typealias Handler<T> = suspend (T) -> Result<Unit>

@Target(AnnotationTarget.FUNCTION)
annotation class Audited(val level: String = "INFO")

object Defaults {
    val text = """
        |multi
        |line ${'$'}{not} $interpolated
    """.trimMargin()
}
