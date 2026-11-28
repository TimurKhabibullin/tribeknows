package dev.tribeknows.engine.analysis

import dev.tribeknows.engine.code.CodeFilesTest
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.SymbolKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FactsCollectorTest {
    private fun service(name: String) = Service("s1", "p1", name, CodeFilesTest.CODE.resolve(name).toRealPath().toString(), ServiceKind.REPOSITORY, 0)

    @Test
    fun `facts of a java spring service`() {
        val scan = FactsCollector.scan(service("shop-orders"))
        val f = scan.facts
        assertEquals("Gradle (Kotlin DSL)", f.buildTool)
        assertEquals("21", f.javaVersion)
        assertEquals("3.5.4", f.springBootVersion, "версия плагина из каталога версий")
        val deps = f.dependencies.associateBy { it.artifact }
        assertEquals("1.6.3", deps.getValue("mapstruct").version, "зависимость из каталога версий")
        assertEquals("annotationProcessor", deps.getValue("mapstruct-processor").configuration)
        assertEquals("1.18.38", deps.getValue("lombok").version)
        assertEquals("testImplementation", deps.getValue("postgresql").let { f.dependencies.first { d -> d.artifact == "postgresql" && d.group == "org.testcontainers" }.configuration })
        for (t in listOf("Spring Boot 3.5.4", "Java 21", "Spring MVC", "Spring Data JPA", "Kafka (Spring Kafka)", "OpenFeign", "Flyway", "Lombok", "MapStruct", "Testcontainers")) {
            assertTrue(t in f.technologies, "$t: ${f.technologies}")
        }
        assertEquals("com.example.orders.OrdersApplication", f.mainClass)
        assertEquals(
            setOf("POST /api/v1/orders", "GET /api/v1/orders/{id}", "GET /api/v1/orders", "POST /api/v1/orders/{id}/pay", "DELETE /api/v1/orders/{id}"),
            f.endpoints.map { "${it.method} ${it.path}" }.toSet(),
        )
        assertEquals("OrderController.pay", f.endpoints.first { it.path.endsWith("/pay") }.handler)
        assertTrue(f.listeners.single().startsWith("delivery.shipment-events → ShipmentEventsListener.onShipment"), f.listeners.toString())
        assertEquals(listOf("src/main/resources/db/migration/V1__create_orders.sql"), f.migrations)
        assertEquals(listOf("src/main/resources/application.yml"), f.configFiles)
        assertEquals(2, f.testFiles)
        assertEquals(1, f.testAnnotations["@WebMvcTest"])
        assertEquals(1, f.testAnnotations["@ExtendWith(MockitoExtension)"])
        assertTrue(f.typesByKind.getValue(SymbolKind.ENTITY).containsAll(listOf("com.example.orders.domain.Order", "com.example.orders.domain.OrderItem")))
        assertTrue(f.packages.any { it.name == "com.example.orders.service" && it.files == 2 })

        // Чаще всего используемые типы — выше в карте репозитория
        assertTrue(scan.rankOf(scan.file("src/main/java/com/example/orders/domain/Order.java")!!) > scan.rankOf(scan.file("src/main/java/com/example/orders/config/KafkaConfig.java")!!))
        val map = FactsCollector.repoMap(scan, 2000)
        assertTrue(map.startsWith("`src/main/java/com/example/orders/"), map)
        assertTrue(map.length <= 2200)
        val text = FactsCollector.render(f)
        assertTrue(text.contains("POST /api/v1/orders/{id}/pay → OrderController.pay"))
    }

    @Test
    fun `facts of a kotlin service`() {
        val f = FactsCollector.scan(service("shop-billing")).facts
        assertEquals("2.2.20", f.kotlinVersion)
        assertEquals("3.5.4", f.springBootVersion)
        assertTrue("MockK" in f.technologies && "Spring WebFlux" in f.technologies, f.technologies.toString())
        assertEquals(setOf("POST /api/v1/invoices", "POST /api/v1/invoices/{id}/paid"), f.endpoints.map { "${it.method} ${it.path}" }.toSet())
        assertTrue(f.scheduled.single().contains("InvoiceService.markOverdue"), f.scheduled.toString())
        assertEquals(1, f.testAnnotations["MockK"])
    }
}

/** Реальный проект: Spring PetClinic Microservices (скачивается testdata/fetch-external.sh; без него тест пропускается). */
class PetClinicFactsTest {
    private val root = java.nio.file.Path.of(System.getProperty("tribe.testdata"), "external", "spring-petclinic-microservices")

    @Test
    fun `facts of a maven module take versions from the parent pom`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isDirectory(root), "PetClinic не скачан")
        val module = root.resolve("spring-petclinic-customers-service").toRealPath()
        val f = FactsCollector.scan(Service("c", "p", "customers", module.toString(), ServiceKind.MODULE, 0)).facts
        println(FactsCollector.render(f))
        assertEquals("Maven", f.buildTool)
        assertEquals("17", f.javaVersion)
        assertEquals("4.1.2", f.springBootVersion)
        assertTrue(f.endpoints.any { it.method == "PUT" && it.path == "/owners/{ownerId}" && it.handler == "OwnerResource.updateOwner" }, f.endpoints.toString())
        assertTrue("Spring Data JPA" in f.technologies, f.technologies.toString())
    }
}
