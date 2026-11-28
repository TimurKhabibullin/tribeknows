package dev.tribeknows.engine

import dev.tribeknows.engine.registry.RegistryException
import dev.tribeknows.protocol.ServiceKind
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegistryTest {
    private val f = EngineFixture()
    private val registry get() = f.engine.registry
    private val workspace = Files.createTempDirectory("tribe-ws")

    @AfterTest
    fun close() = f.close()

    @Test
    fun `projects are created renamed and must have unique names`() {
        val p = registry.createProject("  Магазин ")
        assertEquals("Магазин", p.name)
        assertFailsWith<RegistryException> { registry.createProject("магазин") }
        assertEquals("Shop", registry.renameProject(p.id, "Shop").name)
        assertEquals(p.id, registry.findProject("shop")?.id)
        assertFailsWith<RegistryException> { registry.createProject(" ") }
    }

    @Test
    fun `service writes service yaml and excludes tribe folder from git`() {
        val repo = Files.createDirectories(workspace.resolve("payments"))
        Files.createDirectories(repo.resolve(".git/info"))
        Files.writeString(repo.resolve(".git/info/exclude"), "# git ls-files --others --exclude-from=.git/info/exclude\n")
        val p = registry.createProject("Shop")
        val s = registry.createService(p.id, "payments", repo.toString(), ServiceKind.REPOSITORY)

        val yaml = Files.readString(repo.resolve(".tribe/service.yaml"))
        assertTrue("name: \"payments\"" in yaml || "name: payments" in yaml, yaml)
        assertTrue(s.id in yaml)
        val exclude = Files.readAllLines(repo.resolve(".git/info/exclude"))
        assertEquals(1, exclude.count { it == "/.tribe/" })
        // Повторно строка не добавляется
        registry.deleteService(s.id)
        registry.createService(p.id, "payments", repo.toString(), ServiceKind.REPOSITORY)
        assertEquals(1, Files.readAllLines(repo.resolve(".git/info/exclude")).count { it == "/.tribe/" })

        assertFailsWith<RegistryException> { registry.createService(p.id, "other", repo.toString(), ServiceKind.REPOSITORY) }
    }

    @Test
    fun `module service in monorepo is excluded by its relative path`() {
        val repo = Files.createDirectories(workspace.resolve("mono"))
        Files.createDirectories(repo.resolve(".git"))
        val module = Files.createDirectories(repo.resolve("services/orders"))
        val p = registry.createProject("Mono")
        registry.createService(p.id, "orders", module.toString(), ServiceKind.MODULE)
        assertTrue("/services/orders/.tribe/" in Files.readAllLines(repo.resolve(".git/info/exclude")))
    }

    @Test
    fun `discovers gradle and maven modules`() {
        val repo = Files.createDirectories(workspace.resolve("shop"))
        listOf("orders", "payments", "libs/common", "custom-dir").forEach { Files.createDirectories(repo.resolve(it)) }
        Files.writeString(repo.resolve("settings.gradle.kts"), """
            rootProject.name = "shop"
            include(":orders", ":payments")
            include(":libs:common")
            // include(":commented")
            include(":gateway")
            project(":gateway").projectDir = file("custom-dir")
        """.trimIndent())
        val found = registry.discover(repo)
        assertEquals("shop", found.suggestedName)
        assertEquals(listOf("orders", "payments", "common", "gateway"), found.modules.map { it.name })
        assertTrue(found.modules.last().path.endsWith("custom-dir"))

        val maven = Files.createDirectories(workspace.resolve("mvn"))
        Files.createDirectories(maven.resolve("api"))
        Files.writeString(maven.resolve("pom.xml"), "<project><modules><module>api</module><module>missing</module></modules></project>")
        assertEquals(listOf("api"), registry.discover(maven).modules.map { it.name })
    }

    @Test
    fun `service yaml is picked up automatically and paths resolve to the deepest service`() {
        val repo = Files.createDirectories(workspace.resolve("billing"))
        Files.createDirectories(repo.resolve(".tribe"))
        Files.writeString(repo.resolve(".tribe/service.yaml"), "name: billing\nproject: Finance\nid: fixedid123\n")
        val s = assertNotNull(registry.autoRegister(repo))
        assertEquals("billing", s.name)
        assertEquals("fixedid123", s.id)
        assertEquals("Finance", registry.project(s.projectId)?.name)
        assertEquals(s.id, registry.autoRegister(repo)?.id, "повторный вызов не создаёт дубликат")

        val nested = Files.createDirectories(repo.resolve("src/main/kotlin"))
        assertEquals(s.id, registry.resolveService(nested)?.id)
        assertNull(registry.resolveService(workspace))
        assertNull(registry.autoRegister(workspace), "без service.yaml сервис не регистрируется")
    }
}
