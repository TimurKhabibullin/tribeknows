package dev.tribeknows.engine.history

import dev.tribeknows.engine.db.Db
import dev.tribeknows.engine.db.long
import dev.tribeknows.engine.db.str
import dev.tribeknows.engine.db.strOrNull
import dev.tribeknows.protocol.ChatHistory
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.ChatSummary
import dev.tribeknows.protocol.Citation
import dev.tribeknows.protocol.ModelRole
import dev.tribeknows.protocol.StoredMessage
import dev.tribeknows.protocol.TribeJson
import dev.tribeknows.protocol.UsageRow
import kotlinx.serialization.builtins.ListSerializer
import java.sql.ResultSet

/** История диалогов по проектам (FR-6.6) и расход токенов (FR-9.6). */
class HistoryStore(private val db: Db) {
    private val citationsSerializer = ListSerializer(Citation.serializer())

    fun createChat(projectId: String?, title: String): ChatSummary {
        val now = System.currentTimeMillis()
        val chat = ChatSummary(Db.newId(), projectId, title.lines().first().take(80).ifBlank { "Диалог" }, now, now)
        db.update("INSERT INTO chat(id, project_id, title, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
            chat.id, chat.projectId, chat.title, chat.createdAt, chat.updatedAt)
        return chat
    }

    fun chat(id: String): ChatSummary? = db.queryOne("SELECT * FROM chat WHERE id = ?", id, map = ::chat)

    fun chats(projectId: String?, limit: Int = 50): List<ChatSummary> =
        if (projectId == null) db.query("SELECT * FROM chat ORDER BY updated_at DESC LIMIT ?", limit, map = ::chat)
        else db.query("SELECT * FROM chat WHERE project_id = ? ORDER BY updated_at DESC LIMIT ?", projectId, limit, map = ::chat)

    fun append(chatId: String, role: ChatRole, text: String, citations: List<Citation> = emptyList()) {
        val now = System.currentTimeMillis()
        db.tx {
            update("INSERT INTO message(chat_id, role, text, citations, created_at) VALUES (?, ?, ?, ?, ?)",
                chatId, role, text, if (citations.isEmpty()) null else TribeJson.encodeToString(citationsSerializer, citations), now)
            update("UPDATE chat SET updated_at = ? WHERE id = ?", now, chatId)
        }
    }

    fun history(chatId: String): ChatHistory? {
        val chat = chat(chatId) ?: return null
        val messages = db.query("SELECT * FROM message WHERE chat_id = ? ORDER BY id", chatId) { rs ->
            StoredMessage(
                role = ChatRole.valueOf(rs.str("role")),
                text = rs.str("text"),
                citations = rs.strOrNull("citations")?.let { TribeJson.decodeFromString(citationsSerializer, it) }.orEmpty(),
                createdAt = rs.long("created_at"),
            )
        }
        return ChatHistory(chat, messages)
    }

    fun deleteChat(id: String) = db.update("DELETE FROM chat WHERE id = ?", id)

    fun deleteProjectChats(projectId: String) = db.update("DELETE FROM chat WHERE project_id = ?", projectId)

    fun recordUsage(projectId: String?, role: ModelRole, model: String, input: Int?, output: Int?) {
        db.update("INSERT INTO usage(project_id, role, model, input_tokens, output_tokens, created_at) VALUES (?, ?, ?, ?, ?, ?)",
            projectId, role, model, input ?: 0, output ?: 0, System.currentTimeMillis())
    }

    fun usage(projectId: String? = null): List<UsageRow> {
        val sql = "SELECT project_id, role, model, SUM(input_tokens) i, SUM(output_tokens) o, COUNT(*) n FROM usage" +
            (if (projectId != null) " WHERE project_id = ?" else "") + " GROUP BY project_id, role, model ORDER BY n DESC"
        val args = if (projectId != null) arrayOf<Any?>(projectId) else emptyArray()
        return db.query(sql, *args) { rs ->
            UsageRow(rs.strOrNull("project_id"), ModelRole.valueOf(rs.str("role")), rs.str("model"), rs.long("i"), rs.long("o"), rs.long("n"))
        }
    }

    private fun chat(rs: ResultSet) = ChatSummary(rs.str("id"), rs.strOrNull("project_id"), rs.str("title"), rs.long("created_at"), rs.long("updated_at"))
}
