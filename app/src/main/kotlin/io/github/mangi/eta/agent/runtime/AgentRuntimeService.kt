package io.github.mangi.eta.agent.runtime

import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import android.annotation.SuppressLint
import android.app.Service
import android.app.ActivityOptions
import android.app.PendingIntent
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.conversationHandoffStartMode
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.overlay.AgentHapticFeedback
import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayInteractionDraft
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.agent.overlay.AgentOverlayVisibilityPolicy
import io.github.mangi.eta.agent.overlay.applyEvent
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunContext
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.github.mangi.eta.agent.runtime.archive.AgentExternalArchivePayload
import io.github.mangi.eta.agent.runtime.archive.AgentRunArchiveStore
import io.github.mangi.eta.agent.runtime.archive.AgentRuntimeResultStore
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeImageTransfer
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.agent.runtime.ipc.AgentUiHandoffPayload
import io.github.mangi.eta.agent.runtime.ipc.AgentWireText

/**
 * 模块进程内的通用 Agent Runtime。
 *
 * Hook 入口只发送请求和接收结果；模型调用、工具执行、运行状态浮窗都在本服务中完成。
 */
internal class AgentRuntimeService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private val mainHandler = Handler(Looper.getMainLooper())
    private val resultIo = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "agent-result-io") }
    private val serviceMessenger = Messenger(IncomingHandler())
    private val breenoMessenger = Messenger(IncomingHandler(AgentRuntimeWire.BREENO_HANDOFF_SOURCE))

    private val runs = RuntimeRunRegistry()
    private val guiControl = GuiControlCoordinator.shared
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var destroyed = false
    @Volatile private var lastGuiOwnerRunId: String? = null
    private var displayedRun: RuntimeRunRegistry.Run? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var localPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    internal val overlayHost by lazy {
        AgentRuntimeOverlayHost(
            serviceContext = this,
            lifecycleOwner = this,
            savedStateRegistryOwner = this,
            mainHandler = mainHandler,
            currentDisplayedRun = { displayedRun },
            isKeepScreenOn = { keepScreenOn.value },
            onPause = ::requestPause,
            onResume = ::requestResume,
            onStop = ::requestStop,
            guiControl = guiControl,
            onAnswer = ::answerRunUserInput,
            onSupplement = ::requestSupplement,
            onDismissResult = ::dismissResult,
            onOpenEtaFromResult = ::openEtaFromResult,
        )
    }
    private val hideToken = Any()

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        overlayHost.attach()
        Prefs.localAgentPreferences()?.let { prefs ->
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == Prefs.Keys.AGENT_KEEP_SCREEN_ON_ENABLED) {
                    mainHandler.post(::updateKeepScreenOn)
                }
            }
            localPrefsListener = listener
            prefs.registerOnSharedPreferenceChangeListener(listener)
        }
        serviceScope.launch { guiControl.state.collect(::applyGuiControlState) }
        serviceScope.launch {
            VirtualDisplayController.snapshots.collect { snapshot ->
                if (overlayHost.updateVirtualDisplay(snapshot)) {
                    handleAppVisibilityChanged(MainActivity.isInForeground)
                }
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? = when (intent.action) {
        AgentRuntimeWire.ACTION_BIND -> serviceMessenger.binder
        AgentRuntimeWire.ACTION_BIND_BREENO_RUNTIME -> breenoMessenger.binder
        else -> null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_KEEP_ALIVE || runs.all().isEmpty()) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (runs.all().isNotEmpty()) {
            AndroidAgentLogger.debug {
                "Agent runtime client unbound while run is active; detached run continues"
            }
        }
        return false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!destroyed) {
            mainHandler.post { overlayHost.onConfigurationChanged() }
        }
    }

    override fun onDestroy() {
        // 须在取消本服务的运行之前判断，取消后注册表里查不到自己的运行
        val keepVirtualDisplay = guiOwnedOutsideRuntime()
        destroyed = true
        if (activeInstance === this) activeInstance = null
        localPrefsListener?.let { listener ->
            Prefs.localAgentPreferences()?.unregisterOnSharedPreferenceChangeListener(listener)
        }
        localPrefsListener = null
        setKeepScreenOn(false)
        runs.all().forEach { run ->
            run.releaseIncoming()
            val controller = run.session.controller
            val reason = if (controller.isCancelled) {
                controller.interruptionReason ?: AppStrings.get(R.string.runtime_err_stopped, LEGACY_STOPPED_ERROR)
            } else {
                AppStrings.get(R.string.runtime_err_service_stopped, "Agent Runtime 服务已停止")
            }
            run.session.cancel(reason)
        }
        // 暂停只由本服务发起，而操作权协调器是进程级的：遗留的暂停会让 Eta MCP 服务的屏幕操作一直等待
        guiControl.resumeForUser()
        displayedRun = null
        serviceScope.cancel()
        AgentExecutionService.updateRunStatus(this, null, activeRunCount = 0)
        resultIo.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        overlayHost.detachAndDestroy()
        if (!keepVirtualDisplay) VirtualDisplayController.release(this)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    private inner class IncomingHandler(private val entrySource: String? = null) : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            if (msg.sendingUid != Process.myUid()) {
                if (msg.what == AgentRuntimeWire.MSG_START_RUN) {
                    AgentRuntimeWire.closeImageDescriptors(msg.data)
                } else if (msg.what == AgentRuntimeWire.MSG_STEER) {
                    AgentWireText.close(msg.data)
                }
                return
            }
            when (msg.what) {
                AgentRuntimeWire.MSG_START_RUN -> {
                    val data = msg.data
                    if (data == null) {
                        finishWithFailure(
                            AppStrings.get(R.string.runtime_err_missing_body, "Agent Runtime 请求缺少消息体"),
                            msg.replyTo,
                        )
                        return
                    }
                    val incoming = runCatching {
                        AgentRuntimeWire.incomingRunRequestFromBundle(data)
                    }.getOrElse { throwable ->
                        AndroidAgentLogger.warnThrottled("runtime_invalid_start_request") {
                            "Agent runtime rejected invalid start request: type=${throwable.safeLogType()}"
                        }
                        finishWithFailure(
                            AppStrings.get(R.string.runtime_err_invalid_format, "Agent Runtime 请求格式无效"),
                            msg.replyTo,
                        )
                        return
                    }
                    val request = incoming.request
                    if (entrySource != null && !isBreenoRequest(request)) {
                        incoming.close()
                        finishWithFailure(
                            AppStrings.get(R.string.runtime_err_invalid_format, "Agent Runtime 请求格式无效"),
                            msg.replyTo,
                        )
                        return
                    }
                    if (request.runId.isBlank() || (request.operation != AgentRuntimeWire.OP_COMPACT && request.prompt.isBlank() && incoming.images.isEmpty() && !incoming.hasDeferredPrompt)) {
                        incoming.close()
                        finishWithFailure(
                            AppStrings.get(
                                R.string.runtime_err_missing_input,
                                "Agent Runtime 请求缺少 runId 或用户输入",
                            ),
                            msg.replyTo,
                        )
                        return
                    }
                    ingestRunRequest(incoming, msg.replyTo)
                }

                AgentRuntimeWire.MSG_CANCEL -> {
                    val runId = msg.data?.let(AgentRuntimeWire::runIdFromBundle).orEmpty()
                    if (runId.isNotBlank() &&
                        (entrySource == null || runs.get(runId)?.request?.handoff?.source == entrySource)
                    ) cancelRun(runId)
                }

                AgentRuntimeWire.MSG_CANCEL_SUBAGENT -> {
                    val data = msg.data ?: return
                    val (runId, toolCallId, subagentId) = AgentRuntimeWire.cancelSubagentTargetFromBundle(data)
                    if (toolCallId.isNotBlank() || subagentId.isNotBlank()) {
                        io.github.mangi.eta.agent.subagent.SubagentSessionStore.cancelSubagentByUser(
                            parentRunId = runId,
                            toolCallId = toolCallId,
                            subagentId = subagentId,
                        )
                    }
                }

                AgentRuntimeWire.MSG_STEER -> {
                    steerRun(msg.data, msg.replyTo)
                }

                AgentRuntimeWire.MSG_ANSWER_USER_INPUT -> {
                    val data = msg.data ?: return
                    val runId = AgentRuntimeWire.runIdFromBundle(data)
                    val payload = data.getString("payload").orEmpty()
                    val answer = payload.takeIf { runId.isNotBlank() && it.length <= 32_000 }
                        ?.let { runCatching { AgentUserInputCodec.answer(it) }.getOrNull() }
                    val accepted = answer != null && answerRunUserInput(runId, answer)
                    runCatching {
                        msg.replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_ANSWER_USER_INPUT_RESPONSE).apply {
                            this.data = Bundle().apply { putBoolean("accepted", accepted) }
                        })
                    }
                }

                AgentRuntimeWire.MSG_ACK_RESULT -> {
                    val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                    dispatchResultIo { AgentRuntimeResultStore.remove(this@AgentRuntimeService, runId, entrySource) }
                }

                AgentRuntimeWire.MSG_READ_CONTEXT_RESULT -> {
                    val runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return)
                    val owner = msg.data.getString("context_owner").orEmpty()
                    val replyTo = msg.replyTo
                    dispatchResultIo {
                        val target = AgentRuntimeResultStore.readOwned(this@AgentRuntimeService, runId, owner, entrySource)
                        sendResultNow(
                            replyTo,
                            target?.result ?: AgentRuntimeWire.RunResult(
                                runId,
                                false,
                                "",
                                AppStrings.get(
                                    R.string.runtime_err_full_result_unavailable,
                                    "完整运行结果不可用",
                                ),
                                contextSnapshotRef = runId,
                            ),
                        )
                    }
                }

                AgentRuntimeWire.MSG_DRAIN_RESULTS -> {
                    sendDrainedResults(
                        msg.replyTo,
                        msg.data?.getBoolean("complete_result_refs") == true,
                        entrySource ?: msg.data?.getString("handoff_source"),
                    )
                }

                AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN -> {
                    sendActiveRun(msg.replyTo)
                }

                AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS -> {
                    sendActiveRuns(msg.replyTo)
                }

                AgentRuntimeWire.MSG_ATTACH_RUN -> {
                    attachRun(
                        runId = AgentRuntimeWire.runIdFromBundle(msg.data ?: return),
                        replyTo = msg.replyTo,
                    )
                }
            }
        }
    }

    private fun ingestRunRequest(
        incoming: AgentRuntimeWire.IncomingRunRequest,
        replyTo: Messenger?,
    ) {
        val run = admitRun(incoming.request, replyTo, incoming) ?: return
        thread(name = "agent-runtime-image-ingest") {
            val prepared = runCatching {
                run.session.controller.throwIfCancelled()
                run.awaitPredecessors()
                val request = AgentRuntimeImageTransfer.materialize(incoming)
                if (!AgentRuntimeRequestConfigResolver.requiresRuntimeConfig(request)) {
                    request
                } else {
                    val runtimeConfig = runBlocking {
                        when (request.handoff?.source) {
                            AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE -> RuntimeConfigRepository.assistantOverlayRuntimeConfig()
                            AgentRuntimeWire.BREENO_HANDOFF_SOURCE -> RuntimeConfigRepository.currentRuntimeConfig()
                            else -> RuntimeConfigRepository.oauthRuntimeConfigFor(
                                providerId = request.config.providerId,
                                authMode = request.config.authMode,
                                modelName = request.config.model,
                            )
                        }
                    } ?: throw RuntimeConfigUnavailableException()
                    AgentRuntimeRequestConfigResolver.applyRuntimeConfig(request, runtimeConfig)
                }
            }
            mainHandler.post {
                run.releaseIncoming()
                if (destroyed || !runs.contains(run) || run.session.controller.isCancelled) return@post
                prepared.fold(
                    onSuccess = { request ->
                        val permissions = AgentRuntimePolicy.permissions(
                            Prefs.localAgentPreferences()
                        )
                        run.prepared(
                            request.copy(
                                config = AgentRuntimePolicy.constrain(request.config, permissions),
                            ),
                        )
                        executePreparedRun(run)
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("runtime_request_prepare_failed") {
                            "Agent runtime request preparation failed: type=${throwable.safeLogType()}"
                        }
                        failBeforeExecution(
                            run,
                            when (throwable) {
                                is AgentRuntimeImageTransfer.ImageTransferException ->
                                    throwable.message ?: AppStrings.get(
                                        R.string.runtime_err_read_image_failed,
                                        "Agent Runtime 无法读取图片",
                                    )
                                is RuntimeConfigUnavailableException ->
                                    AppStrings.get(
                                        R.string.runtime_err_no_model_configured,
                                        "请先在 Eta 中配置可用的模型",
                                    )
                                else -> AppStrings.get(
                                    R.string.runtime_err_prepare_failed,
                                    "Agent Runtime 无法准备请求",
                                )
                            },
                        )
                    },
                )
            }
        }
    }

    private fun admitRun(
        request: AgentRuntimeWire.RunRequest,
        replyTo: Messenger?,
        incoming: AgentRuntimeWire.IncomingRunRequest? = null,
    ): RuntimeRunRegistry.Run? {
        if (destroyed) {
            incoming?.close()
            sendRequestIngestedTo(replyTo, request.runId)
            sendResultTo(
                replyTo,
                AgentRuntimeWire.RunResult(
                    request.runId,
                    false,
                    "",
                    AppStrings.get(R.string.runtime_err_service_stopped, "Agent Runtime 服务已停止"),
                ),
            )
            return null
        }
        val admission = runs.admit(request) {
            lateinit var session: AgentRuntimeSession
            session = AgentRuntimeSession(
                runId = request.runId,
                operation = request.operation,
                eventSink = { event -> sendEventTo(replyTo, event) },
                resultSink = { result -> sendResultTo(replyTo, result) },
                beforeTerminalPublish = { result ->
                    runs.finish(request.runId, session)?.releaseIncoming()
                    AgentExecutionService.release("run:${request.runId}")
                    if (!isStoppedError(result.error) && request.handoff?.source != AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE) {
                        val context = applicationContext
                        // 服务销毁可能早于外部会话归档，优先打开可用的 Eta 界面。
                        val handoff = request.handoff?.takeUnless {
                            destroyed && !result.ok && it.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE
                        }
                        context.mainExecutor.execute { AgentRunNotification.show(context, handoff, result) }
                    }
                    mainHandler.post {
                        if (!destroyed) {
                            publishExecutionState()
                            updateKeepScreenOn()
                            if (runs.all().isEmpty() && displayedRun == null && !guiControl.state.value.userPaused) stopSelf()
                        }
                    }
                },
            )
            RuntimeRunRegistry.Run(request, session, incoming) {
                sendRequestIngestedTo(replyTo, request.runId)
            }
        }
        val run = when (admission) {
            is RuntimeRunRegistry.Admission.Accepted -> admission.run
            is RuntimeRunRegistry.Admission.Duplicate -> {
                incoming?.close()
                sendRequestIngestedTo(replyTo, request.runId)
                if (replyTo != null) {
                    val attached = admission.run.session.attach(
                        eventSink = { event -> sendEventTo(replyTo, event) },
                        resultSink = { result -> sendResultTo(replyTo, result) },
                    )
                    if (!attached) sendResultTo(
                        replyTo,
                        AgentRuntimeWire.RunResult(
                            request.runId,
                            false,
                            "",
                            AppStrings.get(
                                R.string.runtime_err_finished_recover,
                                "任务已结束，请恢复完整结果",
                            ),
                            contextSnapshotRef = request.runId,
                            operation = request.operation,
                        ),
                    )
                }
                return null
            }
            is RuntimeRunRegistry.Admission.Rejected -> {
                incoming?.close()
                sendRequestIngestedTo(replyTo, request.runId)
                AndroidAgentLogger.debug { "Agent runtime request rejected: code=${admission.code}" }
                sendResultTo(replyTo, AgentRuntimeWire.RunResult(
                    request.runId, false, "", admission.message,
                    operation = request.operation, rewriteTargetMessageId = request.rewriteTargetMessageId,
                ))
                return null
            }
        }
        // Root 入口保留原有绑定服务生命周期；新增 FGS 不能成为厂商后台入口的新前置权限。
        // 定时任务显式关闭运行进度通知且设备具备后台豁免时，同样跳过 FGS，做到运行时 0 通知。
        val silentScheduledRun = isSilentScheduledRun(request)
        val skipForegroundLease = silentScheduledRun &&
            ScheduledTaskRunner.canRunSilentlyWithoutForegroundService(this)
        if (!skipForegroundLease) {
            val allowBoundFallback = RootAccess.isGranted
            val executionHeld = AgentExecutionService.acquire(
                this, "run:${request.runId}", allowBoundFallback = allowBoundFallback,
                onInterrupted = {
                    mainHandler.post { cancelRun(request.runId, getString(R.string.execution_run_interrupted)) }
                },
            ) { mainHandler.post { cancelRun(request.runId) } }
            if (!executionHeld && !allowBoundFallback) {
                failBeforeExecution(
                    run,
                    AppStrings.get(
                        R.string.runtime_err_fgs_start_failed,
                        "无法启动后台执行服务，请返回 Eta 后重试",
                    ),
                )
                return null
            }
            if (request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE) {
                // 运行租约已接管，准备租约无需再向同一任务发送停止请求。
                AgentExecutionService.release(AgentExecutionService.preparationLeaseId(request.runId))
            }
        }
        admission.replacedRuns.forEach { cancelRun(it.runId) }
        runCatching {
            startService(Intent(this, AgentRuntimeService::class.java).setAction(ACTION_KEEP_ALIVE))
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_keep_alive_start_failed") {
                "Agent runtime keep-alive start failed: type=${throwable.safeLogType()}"
            }
        }
        publishExecutionState()
        updateKeepScreenOn()
        return run
    }

    private fun failBeforeExecution(run: RuntimeRunRegistry.Run, message: String) {
        run.releaseIncoming()
        val result = AgentRuntimeWire.RunResult(
            run.runId, false, "", message,
            operation = run.request.operation, rewriteTargetMessageId = run.request.rewriteTargetMessageId,
        )
        dispatchResultIo {
            run.session.complete(result) {
                runCatching { persistRunArtifacts(run.snapshotRequest(), result, emptyList()) }
                    .onFailure { throwable ->
                        AndroidAgentLogger.error("Agent runtime preparation result persistence failed: type=${throwable.safeLogType()}")
                    }
            }
        }
    }

    private fun executePreparedRun(run: RuntimeRunRegistry.Run) {
        if (!runs.contains(run)) return
        val screenOnBinding = run.session.controller.register { mainHandler.post(::updateKeepScreenOn) }
        thread(name = "agent-runtime") {
            try {
                executeRun(run)
            } finally {
                screenOnBinding.close()
            }
        }
    }

    private fun executeRun(run: RuntimeRunRegistry.Run) {
        val outcome = AgentRuntimeRunExecutor(
            context = this,
            guiControl = guiControl,
            currentPermissions = ::currentRuntimePermissions,
            snapshotRequest = run::snapshotRequest,
            onAcceptedEvent = { event, entrySurfaceGuard ->
                val verifiesEntrySurface = AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event) ||
                    AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(event, true, run.hasUsedGuiOverlay)
                val entrySurfaceReady = if (verifiesEntrySurface) {
                    entrySurfaceGuard?.dismissOnce() != false
                } else {
                    run.entrySurfaceReady
                }
                handleAcceptedRunEvent(run, event, entrySurfaceReady)
            },
            onFinalizing = run::markFinalizing,
            persistArtifacts = ::persistRunArtifacts,
        ).execute(run.session, run.request)
        if (!outcome.shouldUpdateHost) return
        postTerminalOverlay(
            run = run,
            result = outcome.result,
        )
    }

    private fun handleAcceptedRunEvent(
        run: RuntimeRunRegistry.Run,
        event: AgentEvent,
        entrySurfaceReady: Boolean,
    ) {
        if (!runs.contains(run)) return
        if (AgentOverlayVisibilityPolicy.shouldDismissEntrySurfaceFor(event) ||
            AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(event, true, run.hasUsedGuiOverlay)) {
            run.entrySurfaceReady = entrySurfaceReady
        }
        if (event is AgentEvent.GuiControlChanged) {
            run.guiStatus = event.status
            if (event.status == GuiControlStatus.Acquired) {
                run.hasUsedGuiOverlay = true
                lastGuiOwnerRunId = run.runId
            }
        }
        mainHandler.post {
            if (destroyed) return@post
            runCatching {
                if (AgentOverlayVisibilityPolicy.shouldRecordForegroundExecution(event, run.entrySurfaceReady, run.hasUsedGuiOverlay)) {
                    run.hasExecutedForegroundTool = true
                    run.hasUsedGuiOverlay = true
                }
                run.overlayState = run.overlayState.applyEvent(event)
                if (run.entrySurfaceReady && AgentOverlayVisibilityPolicy.shouldRevealFor(event)) {
                    run.overlayRequested = true
                }
                val guiState = guiControl.state.value
                val ownsGui = guiState.ownerRunId == run.runId
                // StateFlow 可以合并短暂的获得与释放，顺序事件仍记录最后的 GUI 所有者。
                if (event is AgentEvent.GuiControlChanged && event.status == GuiControlStatus.Acquired &&
                    !guiState.userPaused && lastGuiOwnerRunId == run.runId &&
                    (ownsGui || guiState.ownerRunId == null)) {
                    bindDisplayedRun(run)
                }
                if (event is AgentEvent.UserInputAnswered) {
                    restoreOverlayAfterClarification(run)
                } else if (event is AgentEvent.GuiControlChanged || event is AgentEvent.UserInputRequested) {
                    applyGuiControlState(guiState)
                } else if (displayedRun === run && ownsGui && !run.session.isTerminal) {
                    overlayHost.overlayState = run.overlayState
                    if (run.entrySurfaceReady && run.overlayRequested) ensureOverlayVisible()
                }
                publishExecutionState()
            }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_overlay_event_failed") {
                    "Agent runtime overlay event failed: type=${throwable.safeLogType()}"
                }
            }
        }
    }

    private fun persistRunArtifacts(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>,
    ) {
        // outbox 是终态与在途 checkpoint 之间的提交点；失败时保留 checkpoint 供下次恢复。
        persistCompletedRun(request, result)
        runCatching { persistArchivedRun(request, result, events) }
            .onFailure { throwable ->
                AndroidAgentLogger.error(
                    "Agent runtime archive persistence failed: type=${throwable.safeLogType()}"
                )
            }
    }

    private fun postTerminalOverlay(
        run: RuntimeRunRegistry.Run,
        result: AgentRuntimeWire.RunResult,
    ) {
        mainHandler.post {
            if (destroyed) return@post
            try {
                val finalState = if (result.ok) {
                    run.overlayState.copy(
                        phase = AgentOverlayPhase.FINISHED,
                        status = AgentOverlayStatus.ResultReady,
                        detailText = result.content.trim().ifBlank { run.overlayState.detailText },
                        pendingUserInput = null,
                    )
                } else {
                    val stopped = isStoppedError(result.error)
                    AgentOverlayState(
                        phase = AgentOverlayPhase.FAILED,
                        status = if (stopped) AgentOverlayStatus.Stopped else AgentOverlayStatus.RunFailed,
                        detailText = if (stopped) AppStrings.get(R.string.runtime_err_stopped, LEGACY_STOPPED_ERROR) else result.error.orEmpty(),
                    )
                }
                run.overlayState = finalState
                run.interactionDraft = AgentOverlayInteractionDraft.Empty
                run.overlayRequested = false
                run.capsuleExpanded = false
                run.capsuleExpandedBeforeClarification = null
                val guiState = guiControl.state.value
                val nextPending = if (guiState.ownerRunId == null && !guiState.userPaused) pendingInputRun() else null
                if (nextPending != null && nextPending !== run) {
                    applyGuiControlState(guiState)
                    return@post
                }
                val anotherRunNeedsInput = displayedRun?.let {
                    it !== run && !it.session.isTerminal && it.overlayState.pendingUserInput != null
                } == true
                if (guiState.userPaused || (guiState.ownerRunId != null && guiState.ownerRunId != run.runId) ||
                    anotherRunNeedsInput) return@post
                if (displayedRun !== run && lastGuiOwnerRunId != run.runId) return@post
                bindDisplayedRun(run)
                updateKeepScreenOn()
                runCatching { enterFinalState(finalState) }.onFailure { throwable ->
                    AndroidAgentLogger.warnThrottled("runtime_terminal_overlay_failed") {
                        "Agent runtime terminal overlay failed: type=${throwable.safeLogType()}"
                    }
                }
            } finally {
                publishExecutionState()
            }
        }
    }

    private fun sendEventTo(
        target: Messenger?,
        event: AgentEvent,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_EVENT)
            msg.data = AgentRuntimeWire.eventToBundle(event)
            target?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_event_delivery_failed") {
                "Agent runtime event delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun dispatchResultIo(block: () -> Unit) {
        try {
            resultIo.execute {
                try { block() } catch (failure: Exception) {
                    AndroidAgentLogger.warnThrottled("runtime_result_io_failed") {
                        "Agent runtime result I/O failed: type=${failure.safeLogType()}"
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            AndroidAgentLogger.info("Agent runtime result delivery deferred after service stop")
        }
    }

    private fun sendResultTo(target: Messenger?, result: AgentRuntimeWire.RunResult) {
        dispatchResultIo { sendResultNow(target, result) }
    }

    private fun sendResultNow(
        target: Messenger?,
        result: AgentRuntimeWire.RunResult,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_RESULT)
            msg.data = AgentRuntimeWire.toBundle(result, cacheDir)
            AgentWireText.send(target, msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_result_delivery_failed") {
                "Agent runtime result delivery failed: type=${throwable.safeLogType()}"
            }
            // 不把传输失败伪装成已交付终态；引用使新客户端保留 outbox，等待完整恢复。
            val fallback = AgentRuntimeWire.RunResult(
                result.runId,
                false,
                "",
                AppStrings.get(
                    R.string.runtime_err_result_transfer_failed,
                    "完整结果传输失败，已保存的历史未删除。请重新打开会话恢复。",
                ),
                contextSnapshotRef = result.runId,
                operation = result.operation,
            )
            try {
                target?.send(Message.obtain(null, AgentRuntimeWire.MSG_RESULT).apply {
                    data = AgentRuntimeWire.toBundle(fallback)
                })
            } catch (deliveryFailure: Exception) {
                AndroidAgentLogger.warnThrottled("runtime_result_failure_notice_undelivered") {
                    "Agent runtime result notice undelivered: type=${deliveryFailure.safeLogType()}"
                }
            }
        }
    }

    private fun sendRequestIngestedTo(
        target: Messenger?,
        runId: String,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_REQUEST_INGESTED)
            msg.data = AgentRuntimeWire.ackBundle(runId)
            target?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_ingest_ack_failed") {
                "Agent runtime ingest acknowledgement failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendDrainedResults(replyTo: Messenger?, referencesOnly: Boolean, entrySource: String?) {
        dispatchResultIo { sendDrainedResultsNow(replyTo, referencesOnly, entrySource) }
    }

    private fun sendDrainedResultsNow(replyTo: Messenger?, referencesOnly: Boolean, entrySource: String?) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_DRAIN_RESULTS_RESPONSE)
            msg.data = AgentRuntimeWire.completedRunsToBundle(
                if (referencesOnly || entrySource != null) AgentRuntimeResultStore.pendingPage(this, entrySource)
                else AgentRuntimeResultStore.list(this).take(8)
            )
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_drain_results_failed") {
                "Agent runtime drain results failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendActiveRun(replyTo: Messenger?) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE)
            val snapshots = runs.snapshots()
            val runId = snapshots.firstOrNull { it.runId == guiControl.state.value.ownerRunId }?.runId
                ?: snapshots.firstOrNull()?.runId.orEmpty()
            msg.data = AgentRuntimeWire.ackBundle(runId)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_active_run_delivery_failed") {
                "Agent runtime active run delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun sendActiveRuns(replyTo: Messenger?) {
        runCatching {
            replyTo?.send(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE).apply {
                data = AgentRuntimeWire.activeRunsToBundle(runs.snapshots())
            })
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_active_runs_delivery_failed") {
                "Agent runtime active runs delivery failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun attachRun(runId: String, replyTo: Messenger?) {
        val session = runs.get(runId)?.session
        val attached = replyTo != null &&
            runId.isNotBlank() &&
            session?.runId == runId &&
            session.attach(
                eventSink = { event -> sendEventTo(replyTo, event) },
                resultSink = { result -> sendResultTo(replyTo, result) },
                onReplayComplete = { sendAttachRunResponse(runId, replyTo, attached = true) },
            )
        if (!attached) sendAttachRunResponse(runId, replyTo, attached = false)
    }

    private fun sendAttachRunResponse(runId: String, replyTo: Messenger?, attached: Boolean) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE)
            msg.data = AgentRuntimeWire.attachRunResponseBundle(runId, attached)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_attach_run_delivery_failed") {
                "Agent runtime attach response failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun persistCompletedRun(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult
    ) {
        val handoff = request.handoff ?: return
        AgentRuntimeResultStore.add(
            this,
            AgentRuntimeWire.CompletedRun(
                handoff = handoff,
                result = result,
                createdAt = System.currentTimeMillis()
            )
        )
    }

    private fun persistArchivedRun(
        request: AgentRuntimeWire.RunRequest,
        result: AgentRuntimeWire.RunResult,
        events: List<AgentEvent>
    ) {
        val handoff = request.handoff ?: return
        AgentExternalArchivePayload.from(handoff.payload) ?: return
        val userImagePreviews = if (
            handoff.source == AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE
        ) {
            request.images
                .asSequence()
                .take(MAX_ARCHIVED_USER_IMAGE_PREVIEWS)
                .mapNotNull { image ->
                    AgentImageCodec.previewFromReference(this, image)?.reference
                }
                .toList()
        } else {
            emptyList()
        }
        AgentRunArchiveStore.add(
            this,
            AgentRunArchiveStore.ArchivedRun(
                handoff = handoff,
                events = events,
                result = result,
                createdAt = System.currentTimeMillis(),
                userImagePreviews = userImagePreviews,
            )
        )
    }

    private fun finishWithFailure(
        message: String,
        replyTo: Messenger? = null,
    ) {
        sendResultTo(
            replyTo,
            AgentRuntimeWire.RunResult(runId = "", ok = false, content = "", error = message),
        )
    }

    private fun requestStop(runId: String?) {
        if (runId == null || runs.get(runId) == null) {
            if (!guiControl.state.value.userPaused && displayedRun?.runId == runId &&
                guiControl.state.value.ownerRunId == null) dismissAndStop()
            return
        }
        cancelRun(runId)
    }

    private fun cancelRun(runId: String, interruptionReason: String? = null) {
        if (runId.isBlank()) return
        val run = runs.get(runId) ?: return
        val session = run.session
        if (run.preparing) {
            session.controller.cancel(interruptionReason)
            failBeforeExecution(
                run,
                session.controller.interruptionReason ?: AppStrings.get(R.string.runtime_err_stopped, LEGACY_STOPPED_ERROR),
            )
            return
        }
        if (!session.isTerminal) {
            run.markFinalizing()
            session.controller.cancel(interruptionReason)
            run.overlayState = run.overlayState.copy(status = AgentOverlayStatus.Stopping)
            if (displayedRun === run && !guiControl.state.value.userPaused) overlayHost.overlayState = run.overlayState
            updateKeepScreenOn()
            publishExecutionState()
        }
    }

    private fun steerRun(data: Bundle?, replyTo: Messenger?) {
        if (data == null) {
            sendSteerResponse("", replyTo, accepted = false)
            return
        }
        var runId = ""
        val text = try {
            runId = AgentRuntimeWire.runIdFromBundle(data)
            AgentRuntimeWire.steerTextFromBundle(data).trim()
        } catch (throwable: Throwable) {
            AndroidAgentLogger.warnThrottled("runtime_invalid_steer_request") {
                "Agent runtime rejected invalid steer request: type=${throwable.safeLogType()}"
            }
            ""
        } finally {
            AgentWireText.close(data)
        }
        val run = runId.takeIf(String::isNotBlank)?.let(runs::get)
        val event = run?.let { applySteer(it, text) }
        if (run == null || event == null) {
            sendSteerResponse(runId, replyTo, accepted = false)
            return
        }
        sendSteerResponse(runId, replyTo, accepted = true, supplementIndex = event.index)
    }

    private fun sendSteerResponse(
        runId: String,
        replyTo: Messenger?,
        accepted: Boolean,
        supplementIndex: Int = 0,
    ) {
        runCatching {
            val msg = Message.obtain(null, AgentRuntimeWire.MSG_STEER_RESPONSE)
            msg.data = AgentRuntimeWire.steerResponseBundle(runId, accepted, supplementIndex)
            replyTo?.send(msg)
        }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_steer_response_delivery_failed") {
                "Agent runtime steer response failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun requestPause(runId: String?) {
        if (runId != null) guiControl.pauseForUser(runId)
    }

    private fun requestResume() {
        guiControl.resumeForUser()
    }

    private fun applySteer(run: RuntimeRunRegistry.Run, text: String): AgentEvent.UserSupplementReceived? {
        if (text.isBlank() || !Prefs.isEnabled(Prefs.Keys.AGENT_STEER_ENABLED)) return null
        val event = run.supplement(text) ?: return null
        run.overlayState = run.overlayState.applyEvent(event)
        if (displayedRun === run) overlayHost.overlayState = run.overlayState
        AndroidAgentLogger.info("Agent runtime supplement received: index=${event.index}, chars=${event.text.length}")
        return event
    }

    private fun answerRunUserInput(runId: String, answer: AgentUserInputAnswer): Boolean {
        val run = runs.get(runId) ?: return false
        if (!run.session.answerUserInput(answer)) return false
        run.overlayState = run.overlayState.applyEvent(AgentEvent.UserInputAnswered(answer))
        restoreOverlayAfterClarification(run)
        return true
    }

    private fun requestSupplement(runId: String?, text: String): Boolean {
        val supplementText = text.trim()
        if (supplementText.isBlank() || supplementText.length > 32000) return false
        val run = displayedRun?.takeIf { it.runId == runId } ?: return false
        if (guiControl.state.value.userPaused && guiControl.state.value.ownerRunId == null) return false
        if (runs.get(run.runId) !== run) return false
        return applySteer(run, supplementText) != null
    }

    private fun ensureOverlayVisible() {
        if (!MainActivity.isInForeground || canShowForegroundVirtualDisplay(displayedRun)) {
            overlayHost.showAmbient()
        } else {
            removeAmbientWindows()
        }
    }

    private fun canShowForegroundVirtualDisplay(run: RuntimeRunRegistry.Run?): Boolean =
        overlayHost.virtualDisplayActive && run != null && guiControl.state.value.ownerRunId == run.runId &&
            runs.contains(run) && !run.session.isTerminal && run.entrySurfaceReady && run.overlayState.pendingUserInput == null

    private fun updateKeepScreenOn() {
        val enabled = !destroyed &&
            Prefs.isEnabled(Prefs.Keys.AGENT_KEEP_SCREEN_ON_ENABLED) &&
            runs.all().any { run ->
                !run.session.isTerminal &&
                    !run.session.controller.isCancelled &&
                    !run.session.controller.isPaused
            }
        setKeepScreenOn(enabled)
    }

    private fun pendingInputRun(): RuntimeRunRegistry.Run? =
        displayedRun?.takeIf {
            runs.contains(it) && !it.session.isTerminal && it.entrySurfaceReady && it.overlayState.pendingUserInput != null
        } ?: runs.all().firstOrNull {
            !it.session.isTerminal && it.entrySurfaceReady && it.overlayState.pendingUserInput != null
        }

    private fun applyGuiControlState(guiState: GuiControlCoordinator.State) {
        if (destroyed) return
        val owner = guiState.ownerRunId?.let(runs::get)
        if (owner != null) {
            owner.hasUsedGuiOverlay = true
            if (displayedRun !== owner) {
                bindDisplayedRun(owner)
                AgentHapticFeedback.perform(this, AgentHapticFeedback.Type.RUN_STARTED)
            }
        }
        if (owner?.entrySurfaceReady == true) owner.overlayRequested = true
        when {
            guiState.userPaused -> {
                overlayHost.overlayState = (owner?.overlayState ?: AgentOverlayState.Initial).copy(
                    phase = AgentOverlayPhase.PAUSED,
                    status = AgentOverlayStatus.Paused,
                    detailText = AppStrings.get(R.string.runtime_detail_gui_paused, "手机操作已暂停"),
                )
                owner?.overlayState = overlayHost.overlayState
                if (owner == null || owner.entrySurfaceReady &&
                    (owner.overlayRequested || owner.overlayState.pendingUserInput != null)) ensureOverlayVisible()
                else removeAmbientWindows()
            }
            owner != null -> {
                if (owner.overlayState.phase == AgentOverlayPhase.PAUSED) {
                    owner.overlayState = owner.overlayState.copy(
                        phase = AgentOverlayPhase.RUNNING,
                        status = if (owner.overlayState.pendingUserInput != null) AgentOverlayStatus.WaitingForUser else AgentOverlayStatus.Continuing,
                        detailText = "",
                    )
                }
                overlayHost.overlayState = owner.overlayState
                // 所有权的 StateFlow 可能先于入口关闭确认；只投影已获准显示的运行。
                if (owner.entrySurfaceReady &&
                    (owner.overlayRequested || owner.overlayState.pendingUserInput != null)) ensureOverlayVisible()
                else removeAmbientWindows()
            }
            else -> {
                val pending = pendingInputRun()
                if (pending != null) {
                    bindDisplayedRun(pending)
                    overlayHost.overlayState = pending.overlayState
                    ensureOverlayVisible()
                } else {
                    removeAmbientWindows()
                }
            }
        }
        updateKeepScreenOn()
        publishExecutionState()
    }

    private fun bindDisplayedRun(run: RuntimeRunRegistry.Run) {
        if (displayedRun === run) return
        removeOverlayWindows()
        displayedRun = run
        overlayHost.overlayState = run.overlayState
        overlayHost.setExpansion(run.capsuleExpanded)
    }

    private fun publishExecutionState() {
        val guiState = guiControl.state.value
        val activeRuns = runs.all().filterNot { it.session.isTerminal }
        val visibleRuns = activeRuns.filterNot { isSilentScheduledRun(it.request) }
        val owner = activeRuns.firstOrNull { it.runId == guiState.ownerRunId }
        val promotableBackgroundRun = visibleRuns.firstOrNull { !it.hasUsedGuiOverlay && !it.isEnding }
        val targetRun = owner ?: promotableBackgroundRun ?: visibleRuns.firstOrNull() ?: activeRuns.firstOrNull()
        val allActiveRunsSilent = activeRuns.isNotEmpty() && visibleRuns.isEmpty() && owner == null
        val status = if (owner != null && guiState.userPaused) {
            AgentOverlayStatus.Paused
        } else {
            targetRun?.overlayState?.status
        }
        val handoff = targetRun?.request?.handoff
        val conversationId = handoff
            ?.takeIf { it.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { AgentUiHandoffPayload.from(it.payload).conversationId }
            .orEmpty()
        val archive = handoff
            ?.takeIf { it.source != AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE }
            ?.let { item -> AgentExternalArchivePayload.from(item.payload)?.conversationKey?.let { item.source to it } }
        val resultCardPending = displayedRun?.let { it.isEnding && shouldShowResultCard(it) } == true
        val suppressLiveUpdate = AgentOverlayVisibilityPolicy.shouldSuppressLiveUpdate(
            capsuleVisible = overlayHost.isCapsuleVisible,
            resultCardVisible = overlayHost.isResultCardVisible || resultCardPending,
            virtualDisplayActive = overlayHost.virtualDisplayActive,
            hasActiveGuiOwner = owner != null && !owner.session.isTerminal,
            allActiveRunsSilent = allActiveRunsSilent,
            targetRunUsedGuiOverlay = targetRun?.hasUsedGuiOverlay == true,
            targetRunFinalizing = targetRun?.isEnding == true,
        )
        AgentExecutionService.updateRunStatus(
            this,
            if (allActiveRunsSilent) null else status,
            activeRunCount = if (allActiveRunsSilent) 0 else visibleRuns.size.coerceAtLeast(if (owner != null) 1 else 0),
            conversationId = conversationId,
            archivedSource = archive?.first.orEmpty(),
            archivedKey = archive?.second.orEmpty(),
            startedAtEpochMs = targetRun?.startedAtEpochMs ?: 0L,
            taskTitle = targetRun?.request?.let(::executionTaskTitle).orEmpty(),
            suppressLiveUpdate = suppressLiveUpdate,
        )
    }

    /** 定时任务用任务名；普通对话用本轮提问摘要；压缩与重写等内部操作没有用户任务可展示。 */
    private fun executionTaskTitle(request: AgentRuntimeWire.RunRequest): String {
        scheduledRunContext(request)?.let { return executionTaskSummary(it.taskName) }
        if (request.operation != AgentRuntimeWire.OP_CHAT) return ""
        return executionTaskSummary(request.prompt)
    }

    private fun isSilentScheduledRun(request: AgentRuntimeWire.RunRequest): Boolean =
        scheduledRunContext(request)?.showRunningNotification == false

    private fun scheduledRunContext(request: AgentRuntimeWire.RunRequest): ScheduledTaskRunContext? {
        val handoff = request.handoff ?: return null
        if (handoff.source != AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE) return null
        return AgentExternalArchivePayload.from(handoff.payload)
            ?.adapterPayload
            ?.let(ScheduledTaskRunContext::fromAdapterPayload)
    }

    @SuppressLint("WakelockTimeout")
    private fun setKeepScreenOn(enabled: Boolean) {
        keepScreenOnState.value = enabled
        overlayHost.setKeepScreenOn(enabled)
        if (enabled) {
            val wakeLock = screenWakeLock ?: runCatching {
                @Suppress("DEPRECATION")
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, WAKE_LOCK_TAG)
                    ?.apply { setReferenceCounted(false) }
            }.getOrNull()?.also { screenWakeLock = it }
            if (wakeLock != null && !wakeLock.isHeld) {
                runCatching { wakeLock.acquire() }
            }
        } else {
            screenWakeLock?.let { wakeLock ->
                if (wakeLock.isHeld) runCatching { wakeLock.release() }
            }
        }
    }

    private fun openEtaFromResult(run: RuntimeRunRegistry.Run?) {
        val intent = agentRunOpenIntent(this, run?.request?.handoff)
        val options = ActivityOptions.makeBasic().apply {
            pendingIntentBackgroundActivityStartMode = conversationHandoffStartMode()
        }
        val launched = runCatching {
            PendingIntent.getActivity(
                this, RESULT_OPEN_REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ).send(this, 0, null, null, null, null, options.toBundle())
        }
        if (launched.isFailure) {
            AndroidAgentLogger.warn("Agent runtime result open failed: type=${launched.exceptionOrNull()?.safeLogType()}")
            return
        }
        dismissResult(run)
    }

    private fun dismissResult(run: RuntimeRunRegistry.Run?) {
        if (run != null && displayedRun === run && run.session.isTerminal &&
            guiControl.state.value.ownerRunId == null && !guiControl.state.value.userPaused) dismissAndStop()
    }

    private fun restoreOverlayAfterClarification(run: RuntimeRunRegistry.Run) {
        if (displayedRun !== run) return
        overlayHost.overlayState = run.overlayState
        overlayHost.setExpansion(run.capsuleExpanded)
        val guiState = guiControl.state.value
        if (guiState.ownerRunId == run.runId && run.entrySurfaceReady) {
            overlayHost.setCapsuleInputMode(run.interactionDraft.supplementMode)
        }
        applyGuiControlState(guiState)
    }

    private fun shouldShowResultCard(run: RuntimeRunRegistry.Run?): Boolean =
        AgentOverlayVisibilityPolicy.shouldShowResultCard(
            hasExecutedForegroundTool = run?.hasExecutedForegroundTool == true,
            appVisible = MainActivity.isInForeground,
        )

    private fun enterFinalState(finalState: AgentOverlayState) {
        overlayHost.overlayState = finalState
        if (shouldShowResultCard(displayedRun)) {
            overlayHost.resetExpansion()
            publishExecutionState()
            removeAmbientWindows()
            if (overlayHost.showResultCard()) {
                publishExecutionState()
                mainHandler.removeCallbacksAndMessages(hideToken)
            } else {
                dismissAndStop()
            }
        } else {
            dismissAndStop()
        }
    }

    private fun handleAppVisibilityChanged(isVisible: Boolean) {
        if (destroyed) return
        val guiState = guiControl.state.value
        val owner = guiState.ownerRunId?.let(runs::get)
        if (isVisible && !canShowForegroundVirtualDisplay(owner)) {
            val displayed = displayedRun
            if (displayed != null && displayed.session.isTerminal) dismissAndStop()
            else removeOverlayWindows()
            publishExecutionState()
            return
        }
        val run = owner ?: if (!guiState.userPaused) pendingInputRun() else null
        if (run != null && !run.session.isTerminal && run.entrySurfaceReady &&
            (run.overlayRequested || run.overlayState.pendingUserInput != null)
        ) {
            bindDisplayedRun(run)
            overlayHost.overlayState = run.overlayState
            ensureOverlayVisible()
        } else if (guiState.userPaused) {
            applyGuiControlState(guiState)
            return
        }
        publishExecutionState()
    }

    private fun removeAmbientWindows() {
        VirtualDisplayController.setStageExpanded(false)
        overlayHost.removeAmbientWindows()
    }

    private fun dismissAndStop() {
        // stopSelf 不会销毁仍被客户端绑定的服务；窗口关闭后释放已显示的运行。
        displayedRun = null
        removeOverlayWindows()
        publishExecutionState()
        if (runs.all().isEmpty() && !guiControl.state.value.userPaused) {
            if (!guiOwnedOutsideRuntime()) VirtualDisplayController.release(this)
            stopSelf()
        }
    }

    /** 手机操作权在本服务之外的运行手中（Eta MCP 服务的外部会话）时，虚拟屏归它使用，不能随本服务回收。 */
    private fun guiOwnedOutsideRuntime(): Boolean =
        guiControl.state.value.ownerRunId?.let { runs.get(it) == null } == true

    private fun removeOverlayWindows() {
        VirtualDisplayController.setStageExpanded(false)
        mainHandler.removeCallbacksAndMessages(hideToken)
        overlayHost.removeAllWindows()
    }

    private fun isBreenoRequest(request: AgentRuntimeWire.RunRequest): Boolean {
        val handoff = request.handoff ?: return false
        return handoff.source == AgentRuntimeWire.BREENO_HANDOFF_SOURCE &&
            request.runId.startsWith(AgentRuntimeWire.BREENO_RUN_ID_PREFIX) &&
            handoff.id == request.runId && request.operation == AgentRuntimeWire.OP_CHAT &&
            AgentExternalArchivePayload.from(handoff.payload) != null
    }

    private fun isNightMode(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun isStoppedError(error: String?): Boolean {
        if (error.isNullOrBlank()) return false
        return error == LEGACY_STOPPED_ERROR ||
            error == SYNTHETIC_STOPPED_ERROR ||
            error == "Stopped" ||
            error == AppStrings.get(R.string.runtime_err_stopped, LEGACY_STOPPED_ERROR)
    }

    private fun currentRuntimePermissions(): AgentRuntimePolicy.Permissions =
        AgentRuntimePolicy.permissions(
            Prefs.localAgentPreferences()
        )

    companion object {
        @Volatile
        private var activeInstance: AgentRuntimeService? = null

        // 有活跃任务且开启常亮开关时为 true；同步投影到 App 前台窗口、悬浮窗并持有屏幕唤醒锁。
        private val keepScreenOnState = MutableStateFlow(false)
        val keepScreenOn = keepScreenOnState.asStateFlow()

        internal fun onEtaUiVisibilityChanged() {
            val instance = activeInstance ?: return
            instance.mainHandler.post { instance.handleAppVisibilityChanged(MainActivity.isInForeground) }
        }

        private const val ACTION_KEEP_ALIVE = "io.github.mangi.eta.agent.runtime.KEEP_ALIVE"
        private const val WAKE_LOCK_TAG = "Eta:AgentRun"
        private const val LEGACY_STOPPED_ERROR = "已停止"
        private const val SYNTHETIC_STOPPED_ERROR = "eta_status:stopped"
        private const val HIDE_DELAY_MS = 2_500L
        private const val RESULT_REVIEW_DELAY_MS = 120_000L
        private const val RESULT_OPEN_REQUEST_CODE = 1108
        private const val MAX_ARCHIVED_USER_IMAGE_PREVIEWS = 4
    }

    private class RuntimeConfigUnavailableException : IllegalStateException()
}
