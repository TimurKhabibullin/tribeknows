package dev.tribeknows.engine.ingest

import com.dd.plist.NSData
import com.dd.plist.NSDictionary
import com.dd.plist.NSString
import com.dd.plist.PropertyListParser
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Base64

/** Извлечение основного HTML из сохранённых веб-страниц: MHTML и Safari `.webarchive`. */
object ArchiveFormats {

    /** Safari `.webarchive` — двоичный plist; основной документ лежит в `WebMainResource`. */
    fun webArchiveHtml(bytes: ByteArray): String {
        val root = try {
            PropertyListParser.parse(bytes) as? NSDictionary
        } catch (e: Exception) {
            throw ParseException("Файл .webarchive повреждён: ${e.message}", e)
        } ?: throw ParseException("Файл .webarchive не содержит словаря ресурсов")
        val main = root["WebMainResource"] as? NSDictionary ?: throw ParseException("В .webarchive нет основного документа")
        val data = (main["WebResourceData"] as? NSData)?.bytes() ?: throw ParseException("В .webarchive нет данных страницы")
        val encoding = (main["WebResourceTextEncodingName"] as? NSString)?.content
        return String(data, charset(encoding, data))
    }

    /** MHTML — письмо MIME из нескольких частей; берём первую часть `text/html`. */
    fun mhtmlHtml(bytes: ByteArray): String {
        val text = String(bytes, Charsets.ISO_8859_1) // байты как есть, кодировку части определим по заголовку
        val headerEnd = headerEnd(text, 0) ?: throw ParseException("MHTML без заголовков")
        val topHeaders = headers(text.substring(0, headerEnd))
        val contentType = topHeaders["content-type"].orEmpty()
        val boundary = param(contentType, "boundary")
        val parts: List<Pair<Map<String, String>, String>> = if (boundary == null) {
            listOf(topHeaders to text.substring(bodyStart(text, headerEnd)))
        } else {
            text.split("--$boundary").drop(1).filterNot { it.startsWith("--") }.mapNotNull { raw ->
                val part = raw.trimStart('\r', '\n')
                val end = headerEnd(part, 0) ?: return@mapNotNull null
                headers(part.substring(0, end)) to part.substring(bodyStart(part, end))
            }
        }
        val (headers, body) = parts.firstOrNull { it.first["content-type"].orEmpty().lowercase().startsWith("text/html") }
            ?: throw ParseException("В MHTML нет части text/html")
        val decoded = when (headers["content-transfer-encoding"]?.lowercase()?.trim()) {
            "base64" -> Base64.getMimeDecoder().decode(body.trim())
            "quoted-printable" -> quotedPrintable(body)
            else -> body.toByteArray(Charsets.ISO_8859_1)
        }
        val charsetName = param(headers["content-type"].orEmpty(), "charset")
        return String(decoded, charset(charsetName, decoded))
    }

    private fun headerEnd(text: String, from: Int): Int? {
        val crlf = text.indexOf("\r\n\r\n", from)
        val lf = text.indexOf("\n\n", from)
        return listOf(crlf, lf).filter { it >= 0 }.minOrNull()
    }

    private fun bodyStart(text: String, headerEnd: Int): Int =
        if (text.startsWith("\r\n\r\n", headerEnd)) headerEnd + 4 else headerEnd + 2

    private fun headers(block: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var last: String? = null
        for (line in block.replace("\r\n", "\n").split('\n')) {
            if ((line.startsWith(" ") || line.startsWith("\t")) && last != null) {
                result[last] = result[last] + " " + line.trim()
            } else {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    last = line.substring(0, idx).trim().lowercase()
                    result[last] = line.substring(idx + 1).trim()
                }
            }
        }
        return result
    }

    private fun param(header: String, name: String): String? =
        Regex("""(?i)$name\s*=\s*"?([^";]+)"?""").find(header)?.groupValues?.get(1)?.trim()

    private fun quotedPrintable(body: String): ByteArray {
        val out = ByteArrayOutputStream(body.length)
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '=') {
                if (i + 1 < body.length && (body[i + 1] == '\n' || body[i + 1] == '\r')) {
                    i += if (body.startsWith("\r\n", i + 1)) 3 else 2 // мягкий перенос строки
                    continue
                }
                val hex = body.substring(i + 1, minOf(i + 3, body.length))
                val v = hex.toIntOrNull(16)
                if (v != null && hex.length == 2) {
                    out.write(v)
                    i += 3
                    continue
                }
            }
            out.write(c.code and 0xFF)
            i++
        }
        return out.toByteArray()
    }

    private fun charset(name: String?, data: ByteArray): Charset {
        name?.let { n -> runCatching { return Charset.forName(n.trim()) } }
        // Кодировка из <meta charset> внутри страницы
        val head = String(data, 0, minOf(data.size, 4096), Charsets.ISO_8859_1)
        Regex("""(?i)<meta[^>]+charset\s*=\s*["']?([\w-]+)""").find(head)?.groupValues?.get(1)?.let { n ->
            runCatching { return Charset.forName(n) }
        }
        return Charsets.UTF_8
    }
}
