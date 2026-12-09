package dev.tribeknows.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Вызовы инструментов, написанные моделью текстом. Так отвечают некоторые локальные модели,
 * например qwen2.5-coder в Ollama: инструменты заявлены, но вызов приходит в тексте ответа
 * как `{"name": …, "arguments": {…}}`, иногда в блоке кода или в тегах `<tool_call>`.
 */
internal object TextToolCalls {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val FENCE = Regex("^```[a-zA-Z]*\\s*|\\s*```$")
    private val TAG = Regex("</?tool_call>")

    /** Может ли ответ, начинающийся с [prefix], оказаться вызовом: тогда его текст придерживается до конца. */
    fun mayStart(prefix: String): Boolean {
        var t = prefix.trimStart()
        // Модели с рассуждением начинают с <think>…</think>; вызов может идти после него
        if (THINK_OPEN.startsWith(t) && t.length < THINK_OPEN.length) return true
        if (t.startsWith(THINK_OPEN)) {
            val end = t.indexOf(THINK_CLOSE)
            if (end < 0) return true
            t = t.substring(end + THINK_CLOSE.length).trimStart()
        }
        return t.isEmpty() || t[0] == '{' || t[0] == '[' || t.startsWith("`") || t.startsWith("<")
    }

    /** Вызовы из текста или null, если текст — не вызов известного инструмента. */
    fun parse(text: String, tools: Set<String>): List<LlmToolCall>? {
        val body = withoutThinking(text).trim().replace(TAG, "\n").trim().replace(FENCE, "").trim()
        if (body.isEmpty() || body[0] !in "{[") return null
        val elements = runCatching { listOf(json.parseToJsonElement(body)) }.getOrNull()
            // Несколько объектов подряд, по одному на строку
            ?: body.lines().map { it.trim() }.filter { it.isNotEmpty() }
                .map { line -> runCatching { json.parseToJsonElement(line) }.getOrNull() ?: return null }
        val objects = elements.flatMap { if (it is JsonArray) it.toList() else listOf(it) }
        val calls = objects.mapIndexed { i, e ->
            val o = e as? JsonObject ?: return null
            val fn = o["function"] as? JsonObject ?: o
            val name = (fn["name"] as? JsonPrimitive)?.contentOrNull ?: return null
            if (name !in tools) return null
            LlmToolCall("call_$i", name, arguments(fn["arguments"] ?: fn["parameters"]))
        }
        return calls.ifEmpty { null }
    }

    private fun withoutThinking(text: String): String {
        val t = text.trimStart()
        if (!t.startsWith(THINK_OPEN)) return text
        val end = t.indexOf(THINK_CLOSE)
        return if (end < 0) text else t.substring(end + THINK_CLOSE.length)
    }

    private const val THINK_OPEN = "<think>"
    private const val THINK_CLOSE = "</think>"

    private fun arguments(e: JsonElement?): String = when {
        e == null -> "{}"
        // Аргументы иногда приходят строкой с JSON внутри
        e is JsonPrimitive && e.isString -> e.content.ifBlank { "{}" }
        else -> e.toString()
    }
}
