package dev.tribeknows.engine.ingest

import dev.tribeknows.protocol.SourceFormat
import org.apache.tika.io.TikaInputStream
import org.apache.tika.metadata.Metadata
import org.apache.tika.parser.AutoDetectParser
import org.apache.tika.parser.ParseContext
import org.apache.tika.sax.ToXMLContentHandler
import java.nio.file.Files
import java.nio.file.Path

/** Разбор файла любого поддерживаемого формата в структуру (FR-2.1). */
object DocumentParser {
    private val EXTENSIONS = mapOf(
        "pdf" to SourceFormat.PDF,
        "docx" to SourceFormat.DOCX,
        "doc" to SourceFormat.DOC,
        "html" to SourceFormat.HTML,
        "htm" to SourceFormat.HTML,
        "xhtml" to SourceFormat.HTML,
        "mht" to SourceFormat.MHTML,
        "mhtml" to SourceFormat.MHTML,
        "webarchive" to SourceFormat.WEBARCHIVE,
        "md" to SourceFormat.MARKDOWN,
        "markdown" to SourceFormat.MARKDOWN,
        "txt" to SourceFormat.TEXT,
        "text" to SourceFormat.TEXT,
    )

    val SUPPORTED_EXTENSIONS: Set<String> = EXTENSIONS.keys

    fun formatOf(path: Path): SourceFormat =
        EXTENSIONS[path.fileName.toString().substringAfterLast('.', "").lowercase()] ?: SourceFormat.UNKNOWN

    /** Создание парсера Tika загружает все форматы — дорого, а сам он потокобезопасен. */
    private val tika by lazy { AutoDetectParser() }

    fun parse(path: Path, format: SourceFormat = formatOf(path)): ParsedDocument {
        if (format == SourceFormat.UNKNOWN) throw ParseException("Формат файла не поддерживается: ${path.fileName}")
        val bytes = Files.readAllBytes(path)
        return when (format) {
            SourceFormat.MARKDOWN -> MarkdownParser.parse(decodeText(bytes))
            SourceFormat.TEXT -> MarkdownParser.parsePlain(decodeText(bytes))
            SourceFormat.HTML -> HtmlParser.parse(String(bytes, sniffCharset(bytes)), path.toUri().toString())
            SourceFormat.MHTML -> HtmlParser.parse(ArchiveFormats.mhtmlHtml(bytes))
            SourceFormat.WEBARCHIVE -> HtmlParser.parse(ArchiveFormats.webArchiveHtml(bytes))
            SourceFormat.PDF, SourceFormat.DOCX, SourceFormat.DOC -> parseWithTika(path)
            SourceFormat.UNKNOWN -> throw ParseException("Формат файла не поддерживается: ${path.fileName}")
        }.also { if (it.blocks.isEmpty()) throw ParseException(emptyMessage(format)) }
    }

    private fun emptyMessage(format: SourceFormat) =
        if (format == SourceFormat.PDF) "В PDF нет текстового слоя (скан без распознавания текста)" else "В документе не найден текст"

    private fun parseWithTika(path: Path): ParsedDocument {
        val handler = ToXMLContentHandler()
        val metadata = Metadata()
        try {
            TikaInputStream.get(path).use { input ->
                tika.parse(input, handler, metadata, ParseContext())
            }
        } catch (e: Exception) {
            throw ParseException("Не удалось разобрать ${path.fileName}: ${e.message?.take(300)}", e)
        }
        val detected = metadata.get("Content-Type").orEmpty()
        val expected = mapOf(".pdf" to "pdf", ".docx" to "officedocument", ".doc" to "msword")
            .entries.firstOrNull { path.fileName.toString().lowercase().endsWith(it.key) }?.value
        if (expected != null && expected !in detected) {
            throw ParseException("Файл повреждён или не является документом этого формата (определён как ${detected.substringBefore(';').ifBlank { "неизвестный" }})")
        }
        val parsed = HtmlParser.parseTikaXhtml(handler.toString())
        val title = metadata.get("dc:title")?.trim()?.takeIf { it.isNotEmpty() }
        return if (title != null) parsed.copy(title = title) else parsed
    }

    private fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val decoder = Charsets.UTF_8.newDecoder()
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            String(bytes, java.nio.charset.Charset.forName("windows-1251")) // старые русские документы
        }
    }

    private fun sniffCharset(bytes: ByteArray): java.nio.charset.Charset {
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        Regex("""(?i)<meta[^>]+charset\s*=\s*["']?([\w-]+)""").find(head)?.groupValues?.get(1)?.let { n ->
            runCatching { return java.nio.charset.Charset.forName(n) }
        }
        return Charsets.UTF_8
    }
}
