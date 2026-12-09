package dev.tribeknows.engine

import dev.tribeknows.protocol.ChangeSet
import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMode
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.FileAction
import dev.tribeknows.protocol.FileChange
import dev.tribeknows.protocol.GenerationKind
import dev.tribeknows.protocol.TribeJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Новые поля и события протокола: старые клиенты и старый JSON работают как раньше. */
class ProtocolCompatTest {
    @Test
    fun `agent events round trip with their type names`() {
        val events = listOf(
            ChatEvent.Mode(ChatMode.CHANGE, byModel = true),
            ChatEvent.ToolCall("1:c0", "read_file", "read_file A.java"),
            ChatEvent.ToolResult("1:c0", ok = false, summary = "Ошибка"),
            ChatEvent.Changes(ChangeSet("s", "svc", GenerationKind.AGENT, "t", listOf(FileChange("A.java", "/r/A.java", FileAction.DELETE, "удалить", "", baseHash = "ab")))),
        )
        for (e in events) {
            val json = TribeJson.encodeToString(ChatEvent.serializer(), e)
            assertEquals(e, TribeJson.decodeFromString(ChatEvent.serializer(), json), json)
        }
        assertEquals("tool_call", TribeJson.parseToJsonElement(TribeJson.encodeToString(ChatEvent.serializer(), events[1])).let { (it as kotlinx.serialization.json.JsonObject)["type"].toString().trim('"') })
    }

    @Test
    fun `requests and change sets without the new fields keep the old behaviour`() {
        val request = TribeJson.decodeFromString(ChatRequest.serializer(), """{"messages":[{"role":"USER","text":"Добавь поле"}],"serviceId":"s"}""")
        assertEquals(ChatMode.QUESTION, request.mode, "клиент без поля mode получает обычный чат")
        assertNull(request.changeSet)
        val change = TribeJson.decodeFromString(FileChange.serializer(), """{"path":"A.java","absolutePath":"/r/A.java","action":"MODIFY","purpose":"","content":"x"}""")
        assertNull(change.baseHash)
    }
}
