package dev.tribeknows.engine.index

import org.apache.lucene.analysis.Analyzer
import org.apache.lucene.analysis.CharArraySet
import org.apache.lucene.analysis.LowerCaseFilter
import org.apache.lucene.analysis.StopFilter
import org.apache.lucene.analysis.miscellaneous.LengthFilter
import org.apache.lucene.analysis.core.FlattenGraphFilter
import org.apache.lucene.analysis.core.WhitespaceTokenizer
import org.apache.lucene.analysis.en.EnglishAnalyzer
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper
import org.apache.lucene.analysis.miscellaneous.WordDelimiterGraphFilter
import org.apache.lucene.analysis.ru.RussianAnalyzer
import org.apache.lucene.analysis.standard.StandardAnalyzer

/**
 * Текст индексируется трижды: с русской морфологией, с английской и с разбиением идентификаторов.
 * Так «платежей» находится по запросу «платёж», а `OrderService` — и целиком, и по частям.
 */
object Analyzers {
    const val TEXT_RU = "text_ru"
    const val TEXT_EN = "text_en"
    const val TEXT_CODE = "text_code"

    val SEARCH_FIELDS = listOf(TEXT_RU, TEXT_EN, TEXT_CODE)

    /** Идентификаторы: `OrderService` → `orderservice`, `order`, `service`; `order_id` → `order_id`, `order`, `id`. */
    class CodeAnalyzer(private val forQuery: Boolean) : Analyzer() {
        override fun createComponents(fieldName: String): TokenStreamComponents {
            val tokenizer = WhitespaceTokenizer()
            val flags = WordDelimiterGraphFilter.GENERATE_WORD_PARTS or
                WordDelimiterGraphFilter.GENERATE_NUMBER_PARTS or
                WordDelimiterGraphFilter.SPLIT_ON_CASE_CHANGE or
                WordDelimiterGraphFilter.SPLIT_ON_NUMERICS or
                WordDelimiterGraphFilter.PRESERVE_ORIGINAL or
                WordDelimiterGraphFilter.STEM_ENGLISH_POSSESSIVE
            var stream: org.apache.lucene.analysis.TokenStream = WordDelimiterGraphFilter(tokenizer, flags, null)
            // В индекс граф токенов записать нельзя — выравниваем; запрос оставляем графом
            if (!forQuery) stream = FlattenGraphFilter(stream)
            stream = LowerCaseFilter(stream)
            // Служебные слова («в», «the») в поле идентификаторов дают ложные совпадения
            stream = StopFilter(stream, STOP_WORDS)
            stream = LengthFilter(stream, 2, 255)
            return TokenStreamComponents(tokenizer, stream)
        }
    }

    private val STOP_WORDS = CharArraySet(RussianAnalyzer.getDefaultStopSet().size + 64, true).apply {
        addAll(RussianAnalyzer.getDefaultStopSet())
        addAll(EnglishAnalyzer.ENGLISH_STOP_WORDS_SET)
    }

    /** Значимые термины текста после морфологии и удаления служебных слов — для оценки совпадения. */
    fun terms(text: String): Set<String> {
        val out = HashSet<String>()
        for (field in listOf(TEXT_RU, TEXT_EN)) {
            forQuery(field).tokenStream(field, text).use { ts ->
                val attr = ts.addAttribute(org.apache.lucene.analysis.tokenattributes.CharTermAttribute::class.java)
                ts.reset()
                while (ts.incrementToken()) out += "$field:" + attr.toString()
                ts.end()
            }
        }
        return out
    }

    fun forIndex(): Analyzer = PerFieldAnalyzerWrapper(
        StandardAnalyzer(),
        mapOf(TEXT_RU to RussianAnalyzer(), TEXT_EN to EnglishAnalyzer(), TEXT_CODE to CodeAnalyzer(forQuery = false)),
    )

    fun forQuery(field: String): Analyzer = when (field) {
        TEXT_RU -> RussianAnalyzer()
        TEXT_EN -> EnglishAnalyzer()
        TEXT_CODE -> CodeAnalyzer(forQuery = true)
        else -> StandardAnalyzer()
    }
}
