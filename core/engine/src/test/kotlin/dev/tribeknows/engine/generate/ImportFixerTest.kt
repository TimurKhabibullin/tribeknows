package dev.tribeknows.engine.generate

import dev.tribeknows.engine.analysis.FactsCollector
import dev.tribeknows.engine.code.CodeFilesTest
import dev.tribeknows.protocol.Service
import dev.tribeknows.protocol.ServiceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImportFixerTest {
    private val scan = FactsCollector.scan(Service("s", "p", "orders", CodeFilesTest.CODE.resolve("shop-orders").toRealPath().toString(), ServiceKind.REPOSITORY, 0))
    private val fixer = ImportFixer(scan)

    @Test
    fun `forgotten imports are added the way the service imports them`() {
        val code = """
            package com.example.orders.service;

            import org.junit.jupiter.api.Test;

            class OrderMapperTest {
                // assertThat(x) в комментарии и "Ghost" в строке не считаются
                @Test
                void maps() {
                    Order order = new Order();
                    UUID id = UUID.randomUUID();
                    List<OrderResponse> all = List.of();
                    when(mapper.toResponse(order)).thenReturn(null);
                    assertThat(all).isEmpty();
                    String s = "Ghost";
                    OrderService service = null;
                }

                private void helper() {
                    verify(null);
                }
            }
        """.trimIndent()
        val fixed = fixer.fix("src/test/java/com/example/orders/service/OrderMapperTest.java", code)
        for (line in listOf(
            "import com.example.orders.domain.Order;",
            "import java.util.UUID;",
            "import java.util.List;",
            "import com.example.orders.api.dto.OrderResponse;",
            "import static org.assertj.core.api.Assertions.assertThat;",
            "import static org.mockito.Mockito.when;",
            "import static org.mockito.Mockito.verify;",
        )) assertTrue(fixed.contains(line), "$line\n$fixed")
        assertFalse(fixed.contains("import com.example.orders.service.OrderService;"), "тот же пакет — без импорта")
        assertFalse(fixed.contains("Ghost;"))
        assertFalse(fixed.contains("import java.lang"))
        assertTrue(fixed.indexOf("import org.junit.jupiter.api.Test;") < fixed.indexOf("import com.example.orders.domain.Order;"), "новые импорты — после существующих")
    }

    @Test
    fun `imports from another library version are replaced with the service's own`() {
        val code = """
            package com.example.orders.api;

            import javax.validation.Valid;
            import org.junit.Test;
            import org.mockito.BDDMockito;
            import java.util.ArrayList;
            import static org.mockito.BDDMockito.when;

            class OrderControllerTest {
                @Test
                void creates(@Valid Object body) {
                    new ArrayList<String>();
                }
            }
        """.trimIndent()
        val fixed = fixer.fix("src/test/java/com/example/orders/api/OrderControllerTest.java", code)
        assertTrue(fixed.contains("import jakarta.validation.Valid;"), fixed)
        assertTrue(fixed.contains("import org.junit.jupiter.api.Test;"), fixed)
        assertFalse(fixed.contains("javax.validation") || fixed.contains("import org.junit.Test;"), fixed)
        // Знакомый сервису пакет и неизвестные сервису имена не трогаем
        assertTrue(fixed.contains("import static org.mockito.BDDMockito.when;"), fixed)
        assertTrue(fixed.contains("import java.util.ArrayList;"), fixed)
    }

    @Test
    fun `statics of a library the service already uses are known even if the service never called them`() {
        val code = """
            package com.example.orders.service;

            class OrderServiceExtraTest {
                void rejects() {
                    assertThatCode(() -> {}).doesNotThrowAnyException();
                    assertEquals(1, 1);
                }
            }
        """.trimIndent()
        val fixed = fixer.fix("src/test/java/com/example/orders/service/OrderServiceExtraTest.java", code)
        assertTrue(fixed.contains("import static org.assertj.core.api.Assertions.assertThatCode;"), fixed)
        // JUnit 5 в сервисе есть (`org.junit.jupiter.api.Test`) — значит, и его Assertions
        assertTrue(fixed.contains("import static org.junit.jupiter.api.Assertions.assertEquals;"), fixed)
    }

    @Test
    fun `complete file stays unchanged`() {
        val code = scan.file("src/test/java/com/example/orders/service/OrderServiceTest.java")!!.text
        assertEquals(code, fixer.fix("src/test/java/com/example/orders/service/OrderServiceTest.java", code))
    }
}
