package dev.tribeknows.engine.ingest

/** Структурный элемент документа. Нарезка на фрагменты не разрывает элемент, пока он помещается в предел. */
enum class BlockKind { HEADING, PARAGRAPH, LIST_ITEM, TABLE, CODE }

data class Block(
    val kind: BlockKind,
    val text: String,
    /** Уровень заголовка, 1–6. */
    val level: Int = 0,
    val page: Int? = null,
    val lineStart: Int? = null,
    val lineEnd: Int? = null,
)

data class ParsedDocument(val title: String?, val blocks: List<Block>)

class ParseException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
