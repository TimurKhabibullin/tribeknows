package dev.tribeknows.engine.code

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.copyToRecursively
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CodeFilesTest {
    companion object {
        val CODE: Path = Path.of(System.getProperty("tribe.testdata"), "code")

        /** Копия тестового сервиса во временной папке: тесты меняют файлы. */
        @OptIn(kotlin.io.path.ExperimentalPathApi::class)
        fun copyService(name: String): Path {
            val dir = Files.createTempDirectory("tribe-code").toRealPath().resolve(name)
            CODE.resolve(name).copyToRecursively(dir, followLinks = false, overwrite = false)
            return dir
        }
    }

    private fun repo(): Path {
        val root = copyService("shop-orders")
        root.resolve(".git/info").createDirectories()
        root.resolve(".git/HEAD").writeText("ref: refs/heads/main\n")
        root.resolve("build/classes").createDirectories()
        root.resolve("build/classes/Junk.java").writeText("class Junk {}")
        root.resolve("app.log").writeText("log")
        // В git каталог из .gitignore не попадает, поэтому создаётся здесь
        root.resolve("local-notes").createDirectories()
        root.resolve("local-notes/draft.md").writeText("черновик")
        root.resolve("src/main/java/com/example/orders/Blob.java").writeBytes(byteArrayOf(0, 1, 2, 3))
        root.resolve("src/main/resources/payments-secret.yml").writeText("key: 1")
        root.resolve("src/main/java/com/example/orders/config/SecretsConfig.java").writeText("class SecretsConfig {}")
        root.resolve("ops").createDirectories()
        root.resolve("ops/deploy.yml").writeText("replicas: 3")
        root.resolve(".tribeignore").writeText("ops/\n")
        root.resolve(".tribe/notes").createDirectories()
        root.resolve(".tribe/architecture.md").writeText("# Архитектура\n\nСлои: api, service, domain.\n")
        root.resolve(".tribe/notes/kafka.md").writeText("# Kafka\n\nТопики именуются по шаблону сервис.сущность-events.\n")
        root.resolve(".tribe/service.yaml").writeText("name: orders\nproject: Shop\n")
        root.resolve(".tribe/.proposed").createDirectories()
        root.resolve(".tribe/.proposed/architecture.md").writeText("# Новая версия\n")
        // Вложенный модуль со своим service.yaml — отдельный сервис
        root.resolve("orders-admin/.tribe").createDirectories()
        root.resolve("orders-admin/.tribe/service.yaml").writeText("name: orders-admin\nproject: Shop\n")
        root.resolve("orders-admin/Admin.java").writeText("class Admin {}")
        return root
    }

    @Test
    fun `walk respects ignore rules, secrets and nested services`() {
        val root = repo()
        val files = CodeFiles.list(root).associateBy { it.relative }

        assertTrue("src/main/java/com/example/orders/service/OrderService.java" in files)
        assertTrue("src/main/resources/application.yml" in files)
        assertTrue("build.gradle.kts" in files)
        assertTrue("gradle/libs.versions.toml" in files)
        assertTrue("README.md" in files)
        assertEquals(CodeLang.JAVA, files.getValue("src/main/java/com/example/orders/api/OrderController.java").lang)

        assertFalse(files.keys.any { it.startsWith("build/") }, "каталог сборки")
        assertFalse(files.keys.any { it.startsWith("local-notes/") }, ".gitignore")
        assertFalse(files.keys.any { it.startsWith("ops/") }, ".tribeignore")
        assertFalse(".env" in files, "секреты")
        assertFalse("src/main/resources/payments-secret.yml" in files, "секреты по имени")
        assertTrue("src/main/java/com/example/orders/config/SecretsConfig.java" in files, "код с «secret» в имени — не секрет")
        assertFalse(files.keys.any { it.startsWith("orders-admin/") }, "вложенный сервис индексируется отдельно")
        assertFalse(files.keys.any { it.startsWith(".git/") })

        assertTrue(files.getValue(".tribe/architecture.md").isNote)
        assertTrue(files.getValue(".tribe/notes/kafka.md").isNote)
        assertFalse(".tribe/service.yaml" in files)
        assertFalse(".tribe/.proposed/architecture.md" in files, "предложенные версии заметок не индексируются")
        assertFalse(files.values.filter { !it.isNote }.any { it.relative.startsWith(".tribe") })
    }

    @Test
    fun `single file check uses the same rules`() {
        val root = repo()
        assertNotNull(CodeFiles.check(root, root.resolve("src/main/java/com/example/orders/service/OrderService.java")))
        assertNull(CodeFiles.check(root, root.resolve("build/classes/Junk.java")))
        assertNull(CodeFiles.check(root, root.resolve("local-notes/draft.md")))
        assertNull(CodeFiles.check(root, root.resolve("ops/deploy.yml")))
        assertNull(CodeFiles.check(root, root.resolve(".env")))
        assertNull(CodeFiles.check(root, root.resolve("orders-admin/Admin.java")))
        assertNull(CodeFiles.check(root, root.resolve("src/main/java/Missing.java")))
        assertTrue(CodeFiles.check(root, root.resolve(".tribe/architecture.md"))!!.isNote)
        assertTrue(CodeFiles.looksBinary(Files.readAllBytes(root.resolve("src/main/java/com/example/orders/Blob.java"))))
    }

    @Test
    fun `gitignore of the repository root applies to a module`() {
        val repo = Files.createTempDirectory("tribe-mono").toRealPath()
        repo.resolve(".git").createDirectories()
        repo.resolve(".gitignore").writeText("*.generated.java\n/orders/tmp/\n/other/\n")
        val module = repo.resolve("orders")
        module.resolve("src").createDirectories()
        module.resolve("tmp").createDirectories()
        module.resolve("src/A.java").writeText("class A {}")
        module.resolve("src/B.generated.java").writeText("class B {}")
        module.resolve("tmp/C.java").writeText("class C {}")

        val files = CodeFiles.list(module).map { it.relative }
        assertEquals(listOf("src/A.java"), files)
    }
}
