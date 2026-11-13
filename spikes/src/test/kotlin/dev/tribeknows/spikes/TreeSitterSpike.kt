package dev.tribeknows.spikes

import org.treesitter.TSLanguage
import org.treesitter.TSNode
import org.treesitter.TSParser
import org.treesitter.TreeSitterJava
import org.treesitter.TreeSitterKotlin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Риск: грамматика Kotlin для tree-sitter не обновлялась с 2024 года. Что она не понимает? */
class TreeSitterSpike {
    private data class Problem(val line: Int, val type: String, val text: String)

    private fun sample(name: String): String =
        javaClass.getResource("/samples/$name")!!.readText()

    private fun walk(node: TSNode, visit: (TSNode) -> Unit) {
        visit(node)
        for (i in 0 until node.childCount) walk(node.getChild(i), visit)
    }

    private fun parse(language: TSLanguage, source: String): TSNode {
        val parser = TSParser()
        parser.setLanguage(language)
        return parser.parseString(null, source).rootNode
    }

    private fun problems(root: TSNode, source: String): List<Problem> {
        val lines = source.lines()
        val found = mutableListOf<Problem>()
        walk(root) { n ->
            if (n.isError || n.isMissing) {
                val row = n.startPoint.row
                found += Problem(row + 1, if (n.isMissing) "MISSING ${n.type}" else "ERROR", lines.getOrElse(row) { "" }.trim())
            }
        }
        return found.distinctBy { it.line }
    }

    private fun names(root: TSNode, source: String, types: Set<String>, nameTypes: Set<String>): List<String> {
        val bytes = source.toByteArray()
        val result = mutableListOf<String>()
        walk(root) { n ->
            if (n.type in types) {
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i)
                    if (c.type in nameTypes) {
                        result += String(bytes, c.startByte, c.endByte - c.startByte)
                        break
                    }
                }
            }
        }
        return result
    }

    @Test
    fun `kotlin grammar on a modern file`() {
        val source = sample("Modern.kt")
        val started = System.nanoTime()
        val root = parse(TreeSitterKotlin(), source)
        val ms = (System.nanoTime() - started) / 1_000_000.0

        val issues = problems(root, source)
        val classes = names(root, source, setOf("class_declaration", "object_declaration"), setOf("type_identifier", "simple_identifier", "identifier"))
        val functions = names(root, source, setOf("function_declaration"), setOf("simple_identifier", "identifier"))

        println("[tree-sitter kotlin] разбор ${source.lines().size} строк за %.1f мс".format(ms))
        println("[tree-sitter kotlin] классы и объекты: $classes")
        println("[tree-sitter kotlin] функции: $functions")
        println("[tree-sitter kotlin] проблемных мест: ${issues.size}")
        issues.forEach { println("[tree-sitter kotlin]   строка ${it.line}: ${it.type}: ${it.text}") }

        // Минимум, без которого индекс кода невозможен: основные объявления находятся
        assertTrue(classes.containsAll(listOf("OrderController", "OrderService", "Money", "Status")), "классы: $classes")
        assertTrue(functions.containsAll(listOf("get", "create", "stream", "find")), "функции: $functions")
    }

    @Test
    fun `java grammar on a modern file`() {
        val source = sample("Modern.java")
        val root = parse(TreeSitterJava(), source)
        val issues = problems(root, source)
        val types = names(root, source, setOf("class_declaration", "record_declaration", "interface_declaration"), setOf("identifier"))
        val methods = names(root, source, setOf("method_declaration"), setOf("identifier"))

        println("[tree-sitter java] типы: $types, методы: $methods, проблемных мест: ${issues.size}")
        issues.forEach { println("[tree-sitter java]   строка ${it.line}: ${it.type}: ${it.text}") }

        assertEquals(listOf("Shape", "Circle", "Square", "AreaService"), types)
        assertEquals(listOf("area", "describe", "filter"), methods)
        assertEquals(emptyList(), issues, "современная Java должна разбираться без ошибок")
    }
}
