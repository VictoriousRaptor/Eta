package io.github.mangi.eta.agent.runtime

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import android.os.Messenger
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.ui.MainActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "en-rUS")
class AgentRunNotificationTest {
    private lateinit var service: ServiceController<AgentRuntimeService>
    private var serviceDestroyed = false
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun startService() {
        service = Robolectric.buildService(AgentRuntimeService::class.java).create()
    }

    @After fun cleanup() {
        setEtaVisible(false)
        if (!serviceDestroyed) service.destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun backgroundRunsPostDistinctResultsAndOpenTheirOwnConversations() {
        finish(admit("chat"))
        finish(admit("compact", AgentRuntimeWire.OP_COMPACT))
        val archive = AgentExternalArchivePayload("private request", "voice-conversation", "private title")
        val voice = admit("voice", handoff = AgentRuntimeWire.EntryHandoff(
            "voice", AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, archive.toJson(),
        ))
        finish(voice, error = "private failure")

        val notifications = notifications()
        assertEquals(3, notifications.size)
        val chat = notifications.getValue("chat")
        val compact = notifications.getValue("compact")
        val failed = notifications.getValue("voice")
        assertEquals("Conversation completed", chat.title())
        assertEquals("Model run completed", compact.title())
        assertEquals("Run interrupted", failed.title())
        assertFalse(failed.extras.toString().contains("private"))
        assertFalse(chat.extras.toString().contains("private"))
        assertEquals(Notification.VISIBILITY_PRIVATE, chat.visibility)
        assertFalse(chat.extras.getBoolean(Notification.EXTRA_REQUEST_PROMOTED_ONGOING))
        assertTrue(chat.flags and Notification.FLAG_ONGOING_EVENT == 0)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(chat.channelId).importance)
        for ((id, notification) in listOf("chat" to chat, "compact" to compact)) {
            val intent = shadowOf(notification.contentIntent).savedIntent
            assertEquals(MainActivity.ACTION_OPEN_CONVERSATION_ID, intent.action)
            assertEquals("conversation-$id", intent.getStringExtra(MainActivity.EXTRA_CONVERSATION_ID))
        }
        val archivedIntent = shadowOf(failed.contentIntent).savedIntent
        assertEquals(MainActivity.ACTION_OPEN_ARCHIVED_CONVERSATION, archivedIntent.action)
        assertEquals(AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, archivedIntent.getStringExtra(MainActivity.EXTRA_HANDOFF_SOURCE))
        assertEquals("voice-conversation", archivedIntent.getStringExtra(MainActivity.EXTRA_CONVERSATION_KEY))
    }

    @Test fun visibleEtaAndIntentionalStopsAndScheduledRunsDoNotPostNotifications() {
        setEtaVisible(true)
        finish(admit("visible"))
        finish(admit("visible-error"), error = "failed")
        setEtaVisible(false)
        finish(admit("stopped"), error = "eta_status:stopped")
        finish(admit("scheduled", handoff = AgentRuntimeWire.EntryHandoff(
            "scheduled", AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, "",
        )))

        assertTrue(notifications().isEmpty())
    }

    @Test fun runtimeServiceTerminationPostsAnInterruption() {
        admit("stopping").session.controller.cancel()
        val archive = AgentExternalArchivePayload("private request", "voice-conversation", "private title")
        admit("interrupted", handoff = AgentRuntimeWire.EntryHandoff(
            "interrupted", AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE, archive.toJson(),
        ))
        service.destroy()
        serviceDestroyed = true
        shadowOf(Looper.getMainLooper()).idle()

        val results = notifications()
        assertEquals(setOf("interrupted"), results.keys)
        val notification = results.getValue("interrupted")
        assertEquals("Run interrupted", notification.title())
        assertNull(shadowOf(notification.contentIntent).savedIntent.action)
    }

    @Test fun foregroundServiceTerminationPostsAnInterruption() {
        val runId = "foreground-service-lost"
        val preparationStopped = AtomicBoolean()
        assertTrue(AgentExecutionService.acquire(app, AgentExecutionService.preparationLeaseId(runId)) {
            preparationStopped.set(true)
        })
        val run = admit(runId)
        val execution = Robolectric.buildService(AgentExecutionService::class.java).create()
        val stopCallbacksDelivered = CountDownLatch(1)
        val resultDelivered = CountDownLatch(1)
        assertTrue(AgentExecutionService.acquire(app, "test-drain-sentinel") { stopCallbacksDelivered.countDown() })
        assertTrue(run.session.attach({}, { resultDelivered.countDown() }))

        execution.destroy()
        assertTrue(stopCallbacksDelivered.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(resultDelivered.await(10, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(preparationStopped.get())
        assertEquals("Run interrupted", notifications().getValue(run.runId).title())
    }

    private fun admit(
        id: String,
        operation: String = AgentRuntimeWire.OP_CHAT,
        handoff: AgentRuntimeWire.EntryHandoff = AgentRuntimeWire.EntryHandoff(
            id, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation-$id",
        ),
    ): RuntimeRunRegistry.Run {
        val request = AgentRuntimeWire.RunRequest(
            runId = id,
            prompt = "private request",
            config = AgentModelClient.ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "test-key", model = "test-model", systemPrompt = "",
            ),
            images = emptyList(),
            operation = operation,
            handoff = handoff,
        )
        val method = AgentRuntimeService::class.java.getDeclaredMethod(
            "admitRun", AgentRuntimeWire.RunRequest::class.java, Messenger::class.java,
            AgentRuntimeWire.IncomingRunRequest::class.java,
        ).apply { isAccessible = true }
        return method.invoke(service.get(), request, null, null) as RuntimeRunRegistry.Run
    }

    private fun finish(run: RuntimeRunRegistry.Run, error: String? = null) {
        assertTrue(run.session.complete(AgentRuntimeWire.RunResult(
            run.runId, error == null, "private response", error, operation = run.request.operation,
        )))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun notifications() = manager.activeNotifications.mapNotNull {
        it.tag?.let { tag -> tag to it.notification }
    }.toMap()

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun setEtaVisible(visible: Boolean) {
        MainActivity::class.java.getDeclaredField("isInForeground").apply {
            isAccessible = true
        }.setBoolean(null, visible)
    }
}
