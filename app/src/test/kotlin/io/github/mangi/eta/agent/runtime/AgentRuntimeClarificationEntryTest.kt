package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

import io.github.mangi.eta.agent.runtime.archive.AgentRunCheckpointRecorder
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire

import android.app.Application
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.core.AndroidAgentLogger
import java.lang.reflect.InvocationTargetException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimeClarificationEntryTest {
    @Test
    fun failedEntryDismissalReturnsToolErrorWithoutPublishingOrWaiting() = checkEntry(false)

    @Test
    fun successfulEntryDismissalStillAnswersTheSameRun() = checkEntry(true)

    @Test
    fun breenoWithoutAccessibilityReturnsToolErrorWithoutWaiting() = checkEntry(false, "breeno")

    @Test
    fun xiaoAiWithoutAccessibilityReturnsToolErrorWithoutWaiting() = checkEntry(false, "xiaoai")

    private fun checkEntry(dismissed: Boolean, source: String = AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE) {
        val controller = AgentRunController()
        val events = mutableListOf<AgentEvent>()
        val session = AgentRuntimeSession("clarify-entry", controller, eventSink = events::add)
        var dismissCalls = 0
        val guard = EntrySurfaceGuard.from(
            AgentRuntimeWire.EntryHandoff("entry", source, "{}", true),
            AndroidAgentLogger,
            etaVoiceSurfaceDismissal = { dismissCalls++; dismissed },
        )
        val executor = AgentRuntimeRunExecutor(
            RuntimeEnvironment.getApplication(),
            currentPermissions = { AgentRuntimePolicy.Permissions(terminalTools = false, browserTools = false) },
            snapshotRequest = { it },
            guiControl = GuiControlCoordinator(),
            onAcceptedEvent = { event, entry ->
                if (event is AgentEvent.UserInputRequested) {
                    entry?.dismissOnce()
                    // An erroneously published request is answered so a regression cannot hang the test.
                    assertTrue(controller.answerUserInput(AgentUserInputAnswer(event.request.id, mapOf("q" to "答案"))))
                }
            },
            persistArtifacts = { _, _, _ -> },
        )
        val accept = AgentRuntimeRunExecutor::class.java.getDeclaredMethod(
            "acceptEvent", AgentRuntimeSession::class.java, AgentEvent::class.java,
            MutableList::class.java, EntrySurfaceGuard::class.java, AgentRunCheckpointRecorder::class.java,
        ).apply { isAccessible = true }
        var round = 0
        var toolResult: JSONObject? = null
        var requestId: String? = null
        val provider = object : AgentProviderClient {
            override val id = "clarify-entry-test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)

            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                if (round++ == 0) {
                    val call = AgentModelClient.ToolCall(
                        id = "ask",
                        name = "request_user_input",
                        argumentsJson = """{"questions":[{"id":"q","question":"问题？"}]}""",
                    )
                    return ProviderResponse(AgentMessage.assistant(toolCalls = listOf(call)))
                }
                toolResult = JSONObject(request.messages.filterIsInstance<AgentMessage.ToolResult>().last().content)
                return ProviderResponse(AgentMessage.assistant(content = "继续"))
            }
        }
        val result = AgentModelClient.complete(
            config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid/v1", apiKey = "test", model = "test", systemPrompt = ""),
            prompt = "开始", provider = provider, runController = controller,
            toolExecutor = AgentModelClient.ToolExecutor { error("Clarify must remain local to the loop") },
            onEvent = { event ->
                if (event is AgentEvent.UserInputRequested) requestId = event.request.id
                try {
                    accept.invoke(executor, session, event, null, guard, null)
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            },
        )
        assertEquals("继续", result.content)
        assertEquals(if (source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE) 1 else 0, dismissCalls)
        assertEquals(dismissed, requireNotNull(toolResult).getBoolean("ok"))
        assertEquals(if (dismissed) 1 else 0, events.filterIsInstance<AgentEvent.UserInputRequested>().size)
        assertEquals(if (dismissed) 1 else 0, events.filterIsInstance<AgentEvent.UserInputAnswered>().size)
        if (!dismissed) {
            assertEquals("TOOL_ERROR", requireNotNull(toolResult).getString("code"))
            assertTrue(requireNotNull(toolResult).getString("message").contains("ENTRY_SURFACE_NOT_READY"))
            val replay = mutableListOf<AgentEvent>()
            session.attach(replay::add, {})
            assertTrue(replay.none { it is AgentEvent.UserInputRequested })
        }
        assertFalse(controller.answerUserInput(AgentUserInputAnswer(requireNotNull(requestId), mapOf("q" to "答案"))))
    }
}
