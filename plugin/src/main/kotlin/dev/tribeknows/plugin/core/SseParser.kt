package dev.tribeknows.plugin.core

import java.io.BufferedReader

/** Разбор потока Server-Sent Events: отдаёт содержимое `data:` каждого события. */
object SseParser {
    fun parse(reader: BufferedReader, onData: (String) -> Unit) {
        val data = StringBuilder()
        var hasData = false
        while (true) {
            val line = reader.readLine() ?: break
            when {
                line.isEmpty() -> {
                    if (hasData) onData(data.toString())
                    data.setLength(0)
                    hasData = false
                }
                line.startsWith(":") -> Unit // комментарий, используется как сигнал «соединение живо»
                line.startsWith("data:") -> {
                    if (hasData) data.append('\n')
                    data.append(line.substring(5).removePrefix(" "))
                    hasData = true
                }
                else -> Unit // поля event, id, retry нам не нужны
            }
        }
        // Поток оборвался посреди события — неполное событие по спецификации отбрасывается
    }
}
