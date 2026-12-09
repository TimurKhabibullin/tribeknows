package dev.tribeknows.engine.links

import dev.tribeknows.engine.EngineFixture
import dev.tribeknows.protocol.CreateLinkRequest
import dev.tribeknows.protocol.LinkKind
import dev.tribeknows.protocol.LinkStatus
import dev.tribeknows.protocol.ServiceKind
import dev.tribeknows.protocol.ServiceLink
import dev.tribeknows.protocol.UpdateLinkRequest
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LinkServiceTest {
    private val f = EngineFixture(autoIndexCode = false)
    private val e get() = f.engine
    private val ws = Files.createTempDirectory("tribe-links")

    @AfterTest
    fun close() = f.close()

    private fun write(rel: String, text: String) {
        val p = ws.resolve(rel)
        Files.createDirectories(p.parent)
        Files.writeString(p, text.trimIndent())
    }

    /** Магазин из шести сервисов: каждый вид связи встречается хотя бы раз. */
    private fun shop(): Map<String, String> {
        write(
            "orders/src/main/java/shop/orders/PaymentsClient.java",
            """
            package shop.orders;
            @FeignClient(name = "payments", path = "/api")
            public interface PaymentsClient { }
            """,
        )
        write(
            "orders/src/main/java/shop/orders/OrderEvents.java",
            """
            package shop.orders;
            public class OrderEvents {
                private static final String TOPIC = "order-created";
                private final KafkaTemplate<String, String> kafka;
                private final RabbitTemplate rabbitTemplate;
                void publish(String json) {
                    kafka.send(TOPIC, json);
                    rabbitTemplate.convertAndSend("audit.exchange", "audit.order", json);
                }
                Object price(Channel channel) { return PricingGrpc.newBlockingStub(channel); }
            }
            """,
        )
        write(
            "orders/src/main/resources/application.yml",
            """
            spring:
              application:
                name: orders-app
            inventory:
              url: http://inventory-service:8080/api
            docs: https://docs.example.com/orders
            """,
        )
        write("orders/build.gradle.kts", """dependencies { implementation("com.shop:shop-common:1.0") }""")

        write(
            "payments/pom.xml",
            """
            <project><groupId>com.shop</groupId><artifactId>payments-service</artifactId></project>
            """,
        )
        write("payments/src/main/resources/application.properties", "spring.application.name=payments\ntopics.order=order-created")
        write(
            "payments/src/main/java/shop/payments/OrderListener.java",
            """
            package shop.payments;
            public class OrderListener {
                @KafkaListener(topics = "${'$'}{topics.order}", groupId = "payments")
                void on(String json) { }
            }
            """,
        )

        write("inventory/src/main/resources/application.yml", "spring.application.name: inventory-service")
        // Адрес в тесте — не связь
        write("inventory/src/test/java/shop/inventory/StubTest.java", """class StubTest { String url = "http://payments/"; }""")

        write("shop-common/build.gradle.kts", """group = "com.shop"""")
        write("shop-common/settings.gradle.kts", """rootProject.name = "shop-common"""")
        write("shop-common/src/main/java/shop/common/Money.java", "package shop.common; public record Money(long cents) { }")

        write(
            "audit/src/main/java/shop/audit/AuditListener.java",
            """
            package shop.audit;
            public class AuditListener {
                @RabbitListener(bindings = @QueueBinding(value = @Queue("audit.orders"), exchange = @Exchange("audit.exchange"), key = "audit.order"))
                void on(String json) { }
            }
            """,
        )
        write(
            "pricing/src/main/java/shop/pricing/PricingService.java",
            "package shop.pricing; public class PricingService extends PricingGrpc.PricingImplBase { }",
        )
        val project = e.registry.createProject("Shop")
        return listOf("orders", "payments", "inventory", "shop-common", "audit", "pricing").associateWith { name ->
            e.registry.createService(project.id, name, ws.resolve(name).toString(), ServiceKind.REPOSITORY).id
        }
    }

    private fun List<ServiceLink>.describe() = map { "${it.fromName}->${it.toName} ${it.kind} ${it.detail}" }.sorted()

    @Test
    fun `finds http feign kafka rabbit grpc and library links`() {
        val ids = shop()
        val links = e.links.discover(e.registry.service(ids.getValue("orders"))!!.projectId)
        assertEquals(
            listOf(
                "orders->audit RABBIT audit.exchange",
                "orders->inventory HTTP inventory-service",
                "orders->payments HTTP payments",
                "orders->payments KAFKA order-created",
                "orders->pricing GRPC Pricing",
                "orders->shop-common LIBRARY com.shop:shop-common",
            ),
            links.describe(),
        )
        assertTrue(links.all { it.status == LinkStatus.PROPOSED && !it.manual })
        val feign = links.first { it.kind == LinkKind.HTTP && it.detail == "payments" }.evidence.single()
        assertEquals("src/main/java/shop/orders/PaymentsClient.java" to 2, feign.path to feign.line)
        // У сообщений видны обе стороны: отправка и чтение
        assertEquals(setOf("orders", "payments"), links.first { it.kind == LinkKind.KAFKA }.evidence.map { e.registry.service(it.serviceId)!!.name }.toSet())
    }

    @Test
    fun `decisions survive rediscovery and confirmed links go to service yaml`() {
        val ids = shop()
        val projectId = e.registry.service(ids.getValue("orders"))!!.projectId
        val links = e.links.discover(projectId)
        val kafka = links.first { it.kind == LinkKind.KAFKA }
        val grpc = links.first { it.kind == LinkKind.GRPC }
        e.links.update(kafka.id, UpdateLinkRequest(status = LinkStatus.CONFIRMED))
        e.links.update(grpc.id, UpdateLinkRequest(status = LinkStatus.REJECTED))
        e.links.create(CreateLinkRequest(ids.getValue("inventory"), ids.getValue("payments"), LinkKind.HTTP, "refunds"))

        val again = e.links.discover(projectId)
        assertEquals(LinkStatus.CONFIRMED, again.first { it.id == kafka.id }.status)
        assertEquals(LinkStatus.REJECTED, again.first { it.id == grpc.id }.status)
        assertTrue(again.any { it.manual && it.detail == "refunds" && it.status == LinkStatus.CONFIRMED })

        val yaml = Files.readString(ws.resolve("orders/.tribe/service.yaml"))
        assertTrue("order-created" in yaml && "KAFKA" in yaml, yaml)
        assertTrue("Pricing" !in yaml, yaml)
        assertTrue("refunds" in Files.readString(ws.resolve("inventory/.tribe/service.yaml")))

        // Реестр потерян (переустановка): сервисы подхватываются по service.yaml, подтверждённые связи — оттуда же
        EngineFixture(autoIndexCode = false).use { fresh ->
            val services = ids.keys.map { fresh.engine.registry.autoRegister(ws.resolve(it))!! }
            val restored = fresh.engine.links.discover(services.first().projectId)
            assertEquals(LinkStatus.CONFIRMED, restored.first { it.kind == LinkKind.KAFKA }.status)
            assertEquals(LinkStatus.CONFIRMED, restored.first { it.detail == "refunds" }.status)
            assertEquals(LinkStatus.PROPOSED, restored.first { it.kind == LinkKind.GRPC }.status)
        }
    }

    @Test
    fun `an edited finding is not proposed again, and service yaml keeps links to unknown services`() {
        val ids = shop()
        val orders = e.registry.service(ids.getValue("orders"))!!
        val links = e.links.discover(orders.projectId)
        val found = links.first { it.status == LinkStatus.PROPOSED && it.evidence.isNotEmpty() }
        e.links.update(found.id, UpdateLinkRequest(status = LinkStatus.CONFIRMED, detail = "поправлено"))
        val again = e.links.discover(orders.projectId)
        assertTrue(again.none { it.fromServiceId == found.fromServiceId && it.toServiceId == found.toServiceId && it.detail == found.detail }, again.describe().toString())
        assertTrue(again.any { it.id == found.id && it.detail == "поправлено" && it.status == LinkStatus.CONFIRMED })

        // Коллега зарегистрировал сервис billing, которого здесь нет: его запись в общем файле остаётся
        e.registry.updateServiceYaml(orders) { it.copy(links = it.links + dev.tribeknows.protocol.YamlLink("billing", LinkKind.HTTP, "billing")) }
        val kafka = again.first { it.fromServiceId == orders.id && it.kind == LinkKind.KAFKA }
        e.links.update(kafka.id, UpdateLinkRequest(status = LinkStatus.CONFIRMED))
        val yaml = Files.readString(ws.resolve("orders/.tribe/service.yaml"))
        assertTrue("billing" in yaml && "order-created" in yaml, yaml)
    }

    @Test
    fun `pom with external entities is not expanded`() {
        val secret = Files.createTempFile("tribe-xxe", ".txt")
        Files.writeString(secret, "TOPSECRET")
        write(
            "evil/pom.xml",
            """<?xml version="1.0"?>
            <!DOCTYPE project [ <!ENTITY x SYSTEM "${secret.toUri()}"> ]>
            <project><groupId>g</groupId><artifactId>&x;</artifactId></project>""",
        )
        val p = e.registry.createProject("X")
        val s = e.registry.createService(p.id, "evil", ws.resolve("evil").toString(), dev.tribeknows.protocol.ServiceKind.REPOSITORY, writeServiceYaml = false)
        val profile = LinkExtractor.profile(s)
        assertTrue(profile.artifacts.none { "TOPSECRET" in it } && profile.aliases.none { "TOPSECRET" in it }, profile.toString())
        Files.delete(secret)
    }

    @Test
    fun `search covers linked services with lower weight unless narrowed`() {
        val ids = shop()
        val projectId = e.registry.service(ids.getValue("orders"))!!.projectId
        val links = e.links.discover(projectId)
        e.links.update(links.first { it.kind == LinkKind.KAFKA }.id, UpdateLinkRequest(status = LinkStatus.CONFIRMED))
        e.links.update(links.first { it.kind == LinkKind.GRPC }.id, UpdateLinkRequest(status = LinkStatus.REJECTED))

        val scopes = e.search.scopesFor(null, ids.getValue("orders"))
        val byName = scopes.filter { it.scope.kind == dev.tribeknows.protocol.ScopeKind.SERVICE }.associate { it.serviceName to it.weight }
        assertEquals(mapOf<String?, Double>("orders" to 1.0, "audit" to 0.7, "inventory" to 0.7, "payments" to 0.8, "shop-common" to 0.7), byName)
        // Связь видна и с другой стороны
        assertTrue(e.search.scopesFor(null, ids.getValue("payments")).any { it.serviceName == "orders" })
        assertEquals(2, e.search.scopesFor(null, ids.getValue("orders"), serviceOnly = true).size)
    }

    /** Приёмка этапа 4: вопрос о контракте соседнего сервиса находит ответ в его базе знаний с пометкой сервиса. */
    @Test
    fun `question about a neighbour contract is answered from the linked service`() {
        write("o/orders/src/main/java/shop/orders/PaymentsClient.java", "package shop.orders;\n@FeignClient(name = \"payments\")\npublic interface PaymentsClient { }\n")
        write("o/orders/src/main/java/shop/orders/OrderService.java", "package shop.orders;\npublic class OrderService { void create() { } }\n")
        write(
            "o/payments/src/main/java/shop/payments/RefundController.java",
            """
            package shop.payments;
            /** Возврат платежа: POST /refunds, обязателен заголовок Idempotency-Key, сумма не больше списанной. */
            public class RefundController {
                void refund(String idempotencyKey) { }
            }
            """,
        )
        EngineFixture().use { full ->
            val e = full.engine
            val project = e.registry.createProject("Shop")
            val orders = e.registry.createService(project.id, "orders", ws.resolve("o/orders").toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            e.registry.createService(project.id, "payments", ws.resolve("o/payments").toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
            full.awaitIdle()
            // Связи ищутся сами после регистрации сервисов, с паузой в несколько секунд
            val deadline = System.currentTimeMillis() + 15_000
            while (e.links.links(project.id).isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(100)
            val link = e.links.links(project.id).single()
            assertEquals("orders->payments HTTP payments", listOf(link).describe().single())
            e.links.update(link.id, UpdateLinkRequest(status = LinkStatus.CONFIRMED))

            val question = "Как сделать возврат платежа, какой заголовок Idempotency-Key нужен?"
            val hit = e.search.search(question, e.search.scopesFor(null, orders.id), limit = 3).hits.first()
            assertEquals("payments", hit.link.serviceName)
            assertTrue("Idempotency-Key" in hit.text)
            // Сужение до одного сервиса (FR-5.4): соседний сервис не участвует
            val narrow = e.search.search(question, e.search.scopesFor(null, orders.id, serviceOnly = true), limit = 3).hits
            assertTrue(narrow.none { it.link.serviceName == "payments" })
        }
    }

    @Test
    fun `finds gateway links in spring petclinic microservices`() {
        val root = Path.of(System.getProperty("tribe.testdata"), "external", "spring-petclinic-microservices")
        if (!Files.isDirectory(root)) return
        val project = e.registry.createProject("PetClinic")
        Files.list(root).use { dirs -> dirs.filter { it.fileName.toString().startsWith("spring-petclinic-") && Files.isDirectory(it) }.toList() }.forEach { it: Path ->
            e.registry.createService(project.id, it.fileName.toString().removePrefix("spring-petclinic-"), it.toString(), ServiceKind.MODULE, writeServiceYaml = false)
        }
        // Весь репозиторий тоже зарегистрирован (как бывает после «Инициализировать» на корне): модули из него исключаются
        val whole = e.registry.createService(project.id, "petclinic", root.toString(), ServiceKind.REPOSITORY, writeServiceYaml = false)
        assertEquals(8, e.registry.nestedRoots(whole).size)
        assertTrue(dev.tribeknows.engine.code.CodeFiles.list(root, e.registry.nestedRoots(whole)).none { it.relative.startsWith("spring-petclinic-") })
        val links = e.links.discover(project.id).describe()
        assertTrue(links.none { "petclinic->" in it || "->petclinic " in it }, links.toString())
        assertEquals(13, links.size, links.toString())
        for (target in listOf("customers-service", "visits-service", "vets-service")) {
            assertTrue("api-gateway->$target HTTP $target" in links, links.toString())
        }
        assertTrue("genai-service->customers-service HTTP customers-service" in links, links.toString())
        // Сервисы, которые сами никого не вызывают, связаны только с сервером конфигурации
        assertEquals(listOf("customers-service->config-server HTTP config-server"), links.filter { it.startsWith("customers-service->") })
    }
}
