package dev.tribeknows.engine.code

import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.db.int
import dev.tribeknows.engine.db.long
import dev.tribeknows.engine.db.str
import dev.tribeknows.engine.db.strOrNull
import dev.tribeknows.protocol.CodeIndexInfo
import dev.tribeknows.protocol.SymbolKind
import java.sql.ResultSet

/** Состояние файла сервиса в индексе: по нему ядро решает, что переиндексировать (FR-4.3). */
data class FileState(
    val serviceId: String,
    val path: String,
    val sha256: String,
    val sizeBytes: Long,
    val modifiedAt: Long,
    val lang: CodeLang,
    val kind: SymbolKind,
    val isNote: Boolean,
    val chunkCount: Int,
    val parseErrors: Boolean,
    val embeddingModel: String?,
    val indexedAt: Long,
)

class FileStateStore(private val db: Db) {
    fun all(serviceId: String): List<FileState> =
        db.query("SELECT * FROM file_state WHERE service_id = ?", serviceId, map = ::state)

    fun get(serviceId: String, path: String): FileState? =
        db.queryOne("SELECT * FROM file_state WHERE service_id = ? AND path = ?", serviceId, path, map = ::state)

    fun save(s: FileState) {
        db.update(
            """
            INSERT INTO file_state (service_id, path, sha256, size_bytes, modified_at, lang, kind, is_note, chunk_count, parse_errors, embedding_model, indexed_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (service_id, path) DO UPDATE SET
                sha256 = excluded.sha256, size_bytes = excluded.size_bytes, modified_at = excluded.modified_at,
                lang = excluded.lang, kind = excluded.kind, is_note = excluded.is_note, chunk_count = excluded.chunk_count,
                parse_errors = excluded.parse_errors, embedding_model = excluded.embedding_model, indexed_at = excluded.indexed_at
            """.trimIndent(),
            s.serviceId, s.path, s.sha256, s.sizeBytes, s.modifiedAt, s.lang, s.kind, s.isNote, s.chunkCount, s.parseErrors,
            s.embeddingModel, s.indexedAt,
        )
    }

    fun delete(serviceId: String, path: String) =
        db.update("DELETE FROM file_state WHERE service_id = ? AND path = ?", serviceId, path)

    fun deleteService(serviceId: String) = db.update("DELETE FROM file_state WHERE service_id = ?", serviceId)

    fun info(serviceId: String): CodeIndexInfo {
        val rows = all(serviceId)
        return CodeIndexInfo(
            serviceId = serviceId,
            files = rows.size,
            chunks = rows.sumOf { it.chunkCount },
            parseErrors = rows.count { it.parseErrors },
            lastIndexedAt = rows.maxOfOrNull { it.indexedAt },
            byKind = rows.filter { !it.isNote }.groupingBy { it.kind }.eachCount(),
        )
    }

    private fun state(rs: ResultSet) = FileState(
        serviceId = rs.str("service_id"),
        path = rs.str("path"),
        sha256 = rs.str("sha256"),
        sizeBytes = rs.long("size_bytes"),
        modifiedAt = rs.long("modified_at"),
        lang = CodeLang.valueOf(rs.str("lang")),
        kind = runCatching { SymbolKind.valueOf(rs.str("kind")) }.getOrDefault(SymbolKind.OTHER),
        isNote = rs.int("is_note") != 0,
        chunkCount = rs.int("chunk_count"),
        parseErrors = rs.int("parse_errors") != 0,
        embeddingModel = rs.strOrNull("embedding_model"),
        indexedAt = rs.long("indexed_at"),
    )
}
