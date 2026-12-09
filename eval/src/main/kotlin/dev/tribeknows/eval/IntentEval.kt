package dev.tribeknows.eval

import dev.tribeknows.engine.agent.Intent
import dev.tribeknows.engine.agent.IntentClassifier
import dev.tribeknows.llm.LangChain4jGateway
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

/**
 * Вопрос или просьба (задача 5.2): `./gradlew :eval:intentEval --args="[provider:model …]"`.
 * Без моделей — только правила: сколько сообщений они решили и сколько из них верно.
 * С моделью неясные сообщения решает она; ключ облачного провайдера берётся из TRIBE_API_KEY.
 */
fun main(args: Array<String>) {
    val file = Path.of("testdata/eval/intents.tsv")
    val cases = Files.readAllLines(file).filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
        val (label, text) = line.split('\t', limit = 2)
        Intent.valueOf(label) to text
    }
    val classifier = IntentClassifier(LangChain4jGateway())
    println("Сообщений: ${cases.size} (просьб ${cases.count { it.first == Intent.CHANGE }}, вопросов ${cases.count { it.first == Intent.QUESTION }})")

    val byRules = cases.map { (label, text) -> Triple(label, text, classifier.byRules(text)) }
    val decided = byRules.filter { it.third != null }
    println("Правила: решили ${decided.size} из ${cases.size}, верно ${decided.count { it.first == it.third }}")
    decided.filter { it.first != it.third }.forEach { println("  ошибка правил: ${it.first} ← ${it.second}") }
    byRules.filter { it.third == null }.forEach { println("  неясно: ${it.first} ← ${it.second}") }

    for (spec in args) {
        val (provider, model) = spec.split(":", limit = 2)
        val settings = ModelSettings(ProviderKind.valueOf(provider.uppercase()), model)
        val key = System.getenv("TRIBE_API_KEY")
        val started = System.nanoTime()
        var asked = 0
        val wrong = mutableListOf<String>()
        runBlocking {
            for ((label, text) in cases) {
                val d = classifier.classify(text, settings, key)
                if (d.byModel) asked++
                if (d.intent != label) wrong += "$label ← $text" + if (d.byModel) " (модель)" else " (правила)"
            }
        }
        val seconds = (System.nanoTime() - started) / 1e9
        val right = cases.size - wrong.size
        println("$spec: верно $right из ${cases.size} (%.0f%%), модель спрошена $asked раз, %.1f с".format(100.0 * right / cases.size, seconds))
        wrong.forEach { println("  ошибка: $it") }

        // Та же модель на всех сообщениях без правил: показывает, зачем нужны правила
        val alone = mutableListOf<String>()
        runBlocking {
            for ((label, text) in cases) {
                val intent = runCatching { classifier.askModel(text, settings, key) }.getOrNull()
                if (intent != label) alone += "$label ← $text (ответ: ${intent ?: "не по формату"})"
            }
        }
        println("$spec без правил: верно ${cases.size - alone.size} из ${cases.size}")
        alone.forEach { println("  ошибка: $it") }
    }
}
