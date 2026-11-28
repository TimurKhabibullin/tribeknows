package dev.tribeknows.engine.code

import dev.tribeknows.protocol.SymbolKind
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CodeChunkerTest {
    private val tokens: (String) -> Int = { it.length / 3 + 1 }
    private val chunker = CodeChunker(tokens, maxTokens = 500)
    private val orders = CodeFilesTest.CODE.resolve("shop-orders")
    private val billing = CodeFilesTest.CODE.resolve("shop-billing")

    private fun parse(root: Path, relative: String): ParsedCode {
        val lang = CodeFiles.langOf(relative.substringAfterLast('/'))!!
        return chunker.chunk(relative, lang, root.resolve(relative).readText())
    }

    private fun ParsedCode.check(maxTokens: Int = 500) {
        for (c in chunks) {
            assertTrue(tokens(chunker.prefix("x", c.headingPath) + "\n" + c.text) <= maxTokens + 40, "фрагмент длиннее предела: ${c.symbol}")
            assertTrue(c.lineStart in 1..c.lineEnd, "строки: ${c.lineStart}-${c.lineEnd}")
        }
    }

    @Test
    fun `large Java class becomes header plus one chunk per method`() {
        val rel = "src/main/java/com/example/orders/service/OrderService.java"
        val parsed = parse(orders, rel)
        parsed.check()
        assertEquals("com.example.orders.service", parsed.packageName)
        assertTrue("org.springframework.transaction.annotation.Transactional" in parsed.imports)
        assertFalse(parsed.hasErrors)

        val type = parsed.types.single()
        assertEquals("OrderService", type.name)
        assertEquals("com.example.orders.service.OrderService", type.qualifiedName)
        assertEquals(SymbolKind.SERVICE, type.kind)
        assertTrue(type.annotations.containsAll(listOf("Service", "RequiredArgsConstructor")))
        assertTrue(type.members.any { it.startsWith("public OrderResponse create(CreateOrderRequest request)") }, type.members.toString())

        val header = parsed.chunks.first { it.symbol == "OrderService" }
        assertTrue(header.text.contains("private final OrderRepository orders;"))
        assertTrue(header.text.contains("public OrderResponse pay(UUID id) {"))
        assertFalse(header.text.contains("payments.reserve"), "в шапке нет тел методов")

        val pay = parsed.chunks.first { it.symbol == "OrderService.pay" }
        assertTrue(pay.text.contains("payments.reserve"))
        assertTrue(pay.text.trimStart().startsWith("/** Резервирует оплату"), "комментарий и аннотации идут с методом")
        assertEquals(SymbolKind.SERVICE, pay.kind)
        assertEquals(listOf("OrderService", "public OrderResponse pay(UUID id)"), pay.headingPath)
        val lines = orders.resolve(rel).readText().lines()
        assertTrue(lines[pay.lineEnd - 1].trim() == "}", "фрагмент метода кончается его закрывающей скобкой")
        assertEquals(setOf("OrderService", "OrderService.create", "OrderService.get", "OrderService.forCustomer", "OrderService.pay", "OrderService.cancel"),
            parsed.chunks.mapNotNull { it.symbol }.toSet())
    }

    @Test
    fun `symbol kinds by annotations, inheritance, names and paths`() {
        val expected = mapOf(
            "src/main/java/com/example/orders/api/OrderController.java" to SymbolKind.CONTROLLER,
            "src/main/java/com/example/orders/domain/Order.java" to SymbolKind.ENTITY,
            "src/main/java/com/example/orders/domain/OrderRepository.java" to SymbolKind.REPOSITORY,
            "src/main/java/com/example/orders/service/OrderMapper.java" to SymbolKind.MAPPER,
            "src/main/java/com/example/orders/client/PaymentClient.java" to SymbolKind.CLIENT,
            "src/main/java/com/example/orders/config/KafkaConfig.java" to SymbolKind.CONFIGURATION,
            "src/main/java/com/example/orders/error/GlobalExceptionHandler.java" to SymbolKind.ERROR_HANDLER,
            "src/main/java/com/example/orders/error/OrderNotFoundException.java" to SymbolKind.EXCEPTION,
            "src/main/java/com/example/orders/api/dto/CreateOrderRequest.java" to SymbolKind.DTO,
            "src/main/java/com/example/orders/messaging/ShipmentEventsListener.java" to SymbolKind.LISTENER,
            "src/main/java/com/example/orders/OrdersApplication.java" to SymbolKind.APPLICATION,
            "src/test/java/com/example/orders/service/OrderServiceTest.java" to SymbolKind.TEST,
            "src/main/resources/application.yml" to SymbolKind.CONFIG,
            "src/main/resources/db/migration/V1__create_orders.sql" to SymbolKind.MIGRATION,
            "build.gradle.kts" to SymbolKind.BUILD,
            "gradle/libs.versions.toml" to SymbolKind.BUILD,
            "README.md" to SymbolKind.DOC,
        )
        for ((rel, kind) in expected) {
            val parsed = parse(orders, rel)
            parsed.check()
            assertEquals(kind, parsed.fileKind, rel)
            assertTrue(parsed.chunks.isNotEmpty(), rel)
            assertTrue(parsed.chunks.all { it.kind == kind }, "$rel: ${parsed.chunks.map { it.kind }}")
        }
        val dto = parse(orders, "src/main/java/com/example/orders/api/dto/CreateOrderRequest.java")
        assertEquals(listOf("CreateOrderRequest", "Item"), dto.types.map { it.name }, "вложенные типы тоже описываются")
        assertEquals("record", dto.types.first().keyword)
    }

    @Test
    fun `kotlin service with companion object`() {
        val parsed = parse(billing, "src/main/kotlin/com/example/billing/InvoiceService.kt")
        parsed.check()
        assertEquals("com.example.billing", parsed.packageName)
        val type = parsed.types.first()
        assertEquals("InvoiceService", type.name)
        assertEquals(SymbolKind.SERVICE, type.kind)
        val symbols = parsed.chunks.mapNotNull { it.symbol }
        assertTrue(symbols.containsAll(listOf("InvoiceService", "InvoiceService.issue", "InvoiceService.markPaid", "InvoiceService.markOverdue", "InvoiceService.totalDue")), symbols.toString())
        val overdue = parsed.chunks.first { it.symbol == "InvoiceService.markOverdue" }
        assertTrue(overdue.text.trimStart().startsWith("@Scheduled"), overdue.text)
    }

    @Test
    fun `small kotlin file is one chunk and kinds come from annotations`() {
        val entity = parse(billing, "src/main/kotlin/com/example/billing/Invoice.kt")
        assertEquals(1, entity.chunks.size)
        assertEquals(SymbolKind.ENTITY, entity.fileKind)
        assertEquals(listOf("Invoice", "InvoiceStatus"), entity.types.map { it.name })
        assertEquals(SymbolKind.REPOSITORY, parse(billing, "src/main/kotlin/com/example/billing/InvoiceRepository.kt").fileKind)
        assertEquals(SymbolKind.CONTROLLER, parse(billing, "src/main/kotlin/com/example/billing/InvoiceController.kt").fileKind)
        assertEquals(SymbolKind.APPLICATION, parse(billing, "src/main/kotlin/com/example/billing/BillingApplication.kt").fileKind)
        assertEquals(SymbolKind.TEST, parse(billing, "src/test/kotlin/com/example/billing/InvoiceServiceTest.kt").fileKind)
    }

    @Test
    fun `kotlin syntax the grammar does not know is not lost`() {
        val text = CodeFilesTest.CODE.resolve("samples/Modern.kt").readText()
        val small = CodeChunker(tokens, maxTokens = 500, targetTokens = 120)
        val parsed = small.chunk("src/main/kotlin/Modern.kt", CodeLang.KOTLIN, text)
        assertTrue(parsed.hasErrors, "в образце есть конструкции, которых грамматика не знает (docs/adr/0004)")
        val all = parsed.chunks.joinToString("\n") { it.text }
        // Каждая значимая строка файла попала хотя бы в один фрагмент
        val missing = text.lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("import ") && !it.startsWith("package ") && it != "}" && it != "{" }
            .filter { !all.contains(it) }
        assertEquals(emptyList(), missing)
        assertNotNull(parsed.chunks.firstOrNull { it.text.contains("fun interface PriceRule") })
        val controller = parsed.chunks.first { it.symbol?.startsWith("OrderController") == true }
        assertTrue(controller.text.contains("@RestController"), "аннотации над классом идут с ним, даже если грамматика их не связала")
        assertEquals(SymbolKind.CONTROLLER, controller.kind)
    }

    @Test
    fun `java sample with records, sealed types and switch patterns`() {
        val parsed = chunker.chunk("src/main/java/Modern.java", CodeLang.JAVA, CodeFilesTest.CODE.resolve("samples/Modern.java").readText())
        assertFalse(parsed.hasErrors)
        assertEquals(listOf("Shape", "Circle", "Square", "AreaService"), parsed.types.map { it.name })
    }

    @Test
    fun `config and sql are cut by sections`() {
        val yml = parse(orders, "src/main/resources/application.yml")
        assertTrue(yml.chunks.first().headingPath.containsAll(listOf("spring", "clients", "server")), yml.chunks.map { it.headingPath }.toString())
        val small = CodeChunker(tokens, maxTokens = 500, targetTokens = 60)
        val sql = small.chunk("db/migration/V1__create_orders.sql", CodeLang.SQL, orders.resolve("src/main/resources/db/migration/V1__create_orders.sql").readText())
        assertTrue(sql.chunks.size >= 2, sql.chunks.map { it.headingPath }.toString())
        assertTrue(sql.chunks.first().headingPath.first().startsWith("CREATE TABLE orders"))
        assertTrue(sql.chunks.none { c -> c.text.contains("CREATE TABLE orders") && c.text.contains("CREATE TABLE order_items") })
    }
}
