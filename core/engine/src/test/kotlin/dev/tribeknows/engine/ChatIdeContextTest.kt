package dev.tribeknows.engine

import dev.tribeknows.protocol.ChatEvent
import dev.tribeknows.protocol.ChatMessage
import dev.tribeknows.protocol.ChatRequest
import dev.tribeknows.protocol.ChatRole
import dev.tribeknows.protocol.IdeContext
import dev.tribeknows.protocol.ModelSettings
import dev.tribeknows.protocol.ProviderKind
import dev.tribeknows.protocol.Scope
import dev.tribeknows.protocol.Settings
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatIdeContextTest {
    private val code = """
        public record OwnerDetails(int id, String firstName, String lastName, String address, String city, String telephone, List<PetDetails> pets) {
        }
    """.trimIndent()

    @Test
    fun `code from the editor is the first fragment and unrelated documents stay out`() = runBlocking {
        EngineFixture().use { f ->
            val e = f.engine
            e.settings.put(Settings(chat = ModelSettings(ProviderKind.OLLAMA, "m")))
            val project = e.registry.createProject("Shop")
            e.ingestion.add(Scope.project(project.id), listOf("oncall.pdf", "guide.md", "notes.txt").map { EngineFixture.FORMATS.resolve(it).toString() })
            f.awaitIdle()
            f.gateway.answer = "Поля: id, firstName [1]."

            val ide = IdeContext("/repo/api/dto/OwnerDetails.java", "api/dto/OwnerDetails.java", "Java", code, 1, 2, "OwnerDetails", 1, autoSelected = true)
            val events = e.chat.chat(ChatRequest(listOf(ChatMessage(ChatRole.USER, "какие поля есть в классе OwnerDetails")), projectId = project.id, ide = ide)).toList()

            assertTrue(events.none { it is ChatEvent.Error }, events.toString())
            val prompt = f.gateway.requests.last().messages.last().text
            assertTrue(prompt.contains("[1] api/dto/OwnerDetails.java:1 (OwnerDetails)"), prompt)
            assertFalse(prompt.lines().any { it.startsWith("[2] ") }, "документы без слов вопроса в ответ не попадают: $prompt")
            val citations = events.filterIsInstance<ChatEvent.Citations>().single().citations
            assertEquals("/repo/api/dto/OwnerDetails.java", citations.single().link.path)
        }
    }
}
