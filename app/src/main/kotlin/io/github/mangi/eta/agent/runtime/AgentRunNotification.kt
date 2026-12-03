package io.github.mangi.eta.agent.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload
import io.github.mangi.eta.agent.voice.EtaAssistantOverlayService
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.screens.browser.AgentBrowserActivity

internal object AgentRunNotification {
    private const val CHANNEL = "eta_run_results"
    private const val NOTIFICATION_ID = 1125

    fun show(context: Context, handoff: AgentRuntimeWire.EntryHandoff?, result: AgentRuntimeWire.RunResult) {
        if (MainActivity.isInForeground || AgentBrowserActivity.isInForeground ||
            EtaAssistantOverlayService.isWindowVisible()
        ) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return

        val title = when {
            !result.ok -> R.string.execution_run_interrupted
            result.operation == AgentRuntimeWire.OP_CHAT && handoff != null -> R.string.execution_conversation_completed
            else -> R.string.execution_model_completed
        }
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL, context.getString(R.string.execution_results_channel), NotificationManager.IMPORTANCE_HIGH,
                ),
            )
            val open = PendingIntent.getActivity(
                context, 0, agentRunOpenIntent(context, handoff).setIdentifier(result.runId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(title))
                .setContentText(context.getString(R.string.execution_result_open_hint))
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .build()
            manager.notify(result.runId, NOTIFICATION_ID, notification)
        }.onFailure { failure ->
            AndroidAgentLogger.warnThrottled("runtime_result_notification_failed") {
                "Agent runtime result notification failed: type=${failure.safeLogType()}"
            }
        }
    }
}

internal fun agentRunOpenIntent(context: Context, handoff: AgentRuntimeWire.EntryHandoff?): Intent =
    Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .apply {
            if (handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
                val conversationId = AgentUiHandoffPayload.from(handoff.payload).conversationId
                if (conversationId.isNotBlank()) {
                    action = MainActivity.ACTION_OPEN_CONVERSATION_ID
                    putExtra(MainActivity.EXTRA_CONVERSATION_ID, conversationId)
                }
            } else if (handoff != null) {
                AgentExternalArchivePayload.from(handoff.payload)?.let { archive ->
                    action = MainActivity.ACTION_OPEN_ARCHIVED_CONVERSATION
                    putExtra(MainActivity.EXTRA_HANDOFF_SOURCE, handoff.source)
                    putExtra(MainActivity.EXTRA_CONVERSATION_KEY, archive.conversationKey)
                }
            }
        }
