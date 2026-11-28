package dev.tribeknows.engine.code

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IgnoreRulesTest {
    @Test
    fun `name patterns apply at any depth`() {
        val r = IgnoreRules.of("*.log", "build/", "local-notes")
        assertTrue(r.isIgnored("app.log", false))
        assertTrue(r.isIgnored("a/b/app.log", false))
        assertTrue(r.isIgnored("build", true))
        assertTrue(r.isIgnored("module/build", true))
        assertFalse(r.isIgnored("build", false), "правило с / в конце — только для каталогов")
        assertTrue(r.isIgnored("x/local-notes", true))
        assertFalse(r.isIgnored("src/Main.java", false))
    }

    @Test
    fun `anchored patterns and double star`() {
        val r = IgnoreRules.of("/generated", "docs/**/draft*.md", "src/**/Gen*.java")
        assertTrue(r.isIgnored("generated", true))
        assertFalse(r.isIgnored("sub/generated", true), "ведущий / — только от корня")
        assertTrue(r.isIgnored("docs/draft-1.md", false))
        assertTrue(r.isIgnored("docs/a/b/draft.md", false))
        assertTrue(r.isIgnored("src/main/java/GenFoo.java", false))
        assertFalse(r.isIgnored("src/main/java/Foo.java", false))
    }

    @Test
    fun `negation and nested rule files`() {
        val r = IgnoreRules.of("*.yml", "!application.yml").with("module", listOf("*.sql"))
        assertTrue(r.isIgnored("k8s/deploy.yml", false))
        assertFalse(r.isIgnored("src/main/resources/application.yml", false))
        assertTrue(r.isIgnored("module/db/V1__init.sql", false))
        assertFalse(r.isIgnored("other/db/V1__init.sql", false), "правила вложенного файла — только для его каталога")
    }
}
