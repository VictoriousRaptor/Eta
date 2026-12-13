package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.InfiniteAnimationPolicy
import androidx.compose.ui.platform.WindowRecomposerFactory
import androidx.compose.ui.platform.WindowRecomposerPolicy
import androidx.compose.ui.platform.createLifecycleAwareWindowRecomposer
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.overlay.AgentOverlayInteractionDraft
import io.github.mangi.eta.agent.overlay.AgentOverlayPhase
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.AgentOverlayStatus
import io.github.mangi.eta.agent.overlay.ui.AgentOverlaySpatialState
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.components.AgentClarificationPagerState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSettings
import java.time.Duration

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [36])
class AgentRuntimeOverlayLifecycleTest {
    private lateinit var controller: ServiceController<AgentRuntimeService>
    private lateinit var service: AgentRuntimeService
    private val registry get() = field("runs") as RuntimeRunRegistry
    private val gui get() = field("guiControl") as GuiControlCoordinator

    @Before
    fun setUp() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
        ShadowSettings.setCanDrawOverlays(true)
        controller = Robolectric.buildService(AgentRuntimeService::class.java).create()
        service = controller.get()
        Prefs.initLocal(service)
        Prefs.localAgentPreferences()!!.edit().putBoolean(Prefs.Keys.AGENT_STEER_ENABLED, true).commit()
        ShadowLooper.idleMainLooper()
    }

    @After
    fun tearDown() {
        controller.destroy()
        setForeground(false)
        ShadowSettings.setCanDrawOverlays(false)
    }

    @Test
    fun foregroundVisibilityKeepsActiveRunAndService() {
        val run = run("active")
        setForeground(true)
        ShadowLooper.idleMainLooper()
        assertTrue(registry.contains(run))
        assertFalse(run.session.isTerminal)
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun foregroundCompletionClearsOnlyCompletedRunAndStopsWhenEmpty() {
        val run = run("finished")
        run.overlayRequested = true
        present(run)
        setForeground(true)
        ShadowLooper.idleMainLooper()
        complete(run, ok = true)
        assertFalse(run.overlayRequested)
        assertEquals(AgentOverlayInteractionDraft.Empty, run.interactionDraft)
        assertNull(hostField("capsuleView"))
        assertNull(hostField("resultCardView"))
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun foregroundFailureClearsPendingAndKeepsOtherRunAlive() {
        val failed = run("failed")
        val other = run("other")
        failed.overlayState = waiting("request")
        failed.overlayRequested = true
        other.interactionDraft = AgentOverlayInteractionDraft(supplementText = "仍在编辑")
        present(failed)
        setForeground(true)
        ShadowLooper.idleMainLooper()
        complete(failed, ok = false)
        assertFalse(failed.overlayRequested)
        assertNull(failed.overlayState.pendingUserInput)
        assertEquals("仍在编辑", other.interactionDraft.supplementText)
        assertTrue(registry.contains(other))
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun returningToEtaDismissesTerminalResultAndStopsWhenEmpty() = withRecomposerPolicy { pump ->
        val run = run("result")
        run.hasExecutedForegroundTool = true
        present(run)
        complete(run, ok = true)
        pump()
        assertNotNull(hostField("resultCardView"))
        setForeground(true)
        pump()
        assertNull(hostField("resultCardView"))
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun pendingInputRemainsExpandedAndFocusableAcrossModeChanges() = withRecomposerPolicy { pump ->
        val run = run("pending")
        run.overlayState = waiting("request")
        present(run)
        invoke("ensureOverlayVisible")
        pump()
        invokeHost("setCapsuleInputMode", Boolean::class.javaPrimitiveType!! to false)
        invokeHost("toggleCapsule")
        invokeHost("onCapsuleCollapsedSettled")
        pump()
        val params = hostField("stageParams") as WindowManager.LayoutParams
        assertTrue(expanded().value)
        assertEquals(stageViewport().heightPx, params.height)
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }

    @Test
    fun collapseKeepsStageDimensionsAndRestoresCompactTouchProxy() = withRecomposerPolicy { pump ->
        val run = run("collapse")
        present(run)
        invoke("ensureOverlayVisible")
        pump()
        invokeHost("toggleCapsule")
        pump()
        invokeHost("toggleCapsule")
        invoke("ensureOverlayVisible")
        assertEquals(stageViewport().heightPx, (hostField("stageParams") as WindowManager.LayoutParams).height)
        invokeHost("onCapsuleCollapsedSettled")
        assertEquals(stageViewport().heightPx, (hostField("stageParams") as WindowManager.LayoutParams).height)
        val proxy = hostField("touchProxyParams") as WindowManager.LayoutParams
        assertEquals(0, proxy.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp")
    fun foregroundVirtualDisplayKeepsItsStageAndHandsClarificationToChat() = withRecomposerPolicy { pump ->
        @Suppress("UNCHECKED_CAST")
        val virtualDisplay = hostField("virtualDisplayState") as MutableState<VirtualDisplaySnapshot>
        virtualDisplay.value = VirtualDisplaySnapshot(active = true, displayId = 2)
        val run = run("virtual-clarify")
        val control = gui.openRun(run.runId, run.session.controller)
        control.withAction { }
        present(run)
        invoke("ensureOverlayVisible")
        invokeHost("toggleCapsule")
        pump()
        val params = hostField("stageParams") as WindowManager.LayoutParams
        assertEquals(stageViewport().widthPx, params.width)
        assertEquals(stageViewport().heightPx, params.height)

        val request = waiting("virtual-question").pendingUserInput!!
        event(run, AgentEvent.UserInputRequested(request))
        pump()
        assertEquals(stageViewport().heightPx, params.height)
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(request.id, mapOf("q" to "答案"))))
        pump()
        assertEquals(stageViewport().widthPx, params.width)
        assertEquals(stageViewport().heightPx, params.height)
        assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)

        setForeground(true)
        pump()
        assertSame(params, hostField("stageParams"))
        val otherRun = run("other-question")
        event(otherRun, AgentEvent.UserInputRequested(waiting("other").pendingUserInput!!))
        pump()
        assertSame(run, field("displayedRun"))
        assertSame(params, hostField("stageParams"))

        val foregroundRequest = waiting("foreground-question").pendingUserInput!!
        event(run, AgentEvent.UserInputRequested(foregroundRequest))
        pump()
        assertNull(hostField("capsuleView"))
        event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(foregroundRequest.id, mapOf("q" to "答案"))))
        pump()
        assertEquals(stageViewport().heightPx, (hostField("stageParams") as WindowManager.LayoutParams).height)
        assertTrue(registry.contains(run))
        control.close()
        pump()
        assertNull(hostField("capsuleView"))
        setForeground(false)
        pump()
        assertSame(otherRun, field("displayedRun"))
        assertNotNull(hostField("capsuleView"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun clarificationOnlyOffersPauseWhenItsRunOwnsGuiControl() = withRecomposerPolicy { pump ->
        val run = run("clarify-pause")
        event(run, AgentEvent.UserInputRequested(waiting("request").pendingUserInput!!))
        pump()
        assertFalse(capsuleHasAction(R.string.overlay_pause))
        assertTrue(capsuleHasAction(R.string.action_stop))
        val control = gui.openRun(run.runId, run.session.controller) { event(run, AgentEvent.GuiControlChanged(it)) }
        try {
            control.withAction { }
            pump()
            assertTrue(capsuleHasAction(R.string.overlay_pause))
        } finally {
            control.close()
        }
    }

    @Test
    fun foregroundDetachesWindowsAndBackCallbackWithoutDiscardingPendingDraft() = withRecomposerPolicy { pump ->
        val run = run("pending")
        run.overlayRequested = true
        run.overlayState = waiting("request")
        run.interactionDraft = run.interactionDraft.copy(
            clarificationState = AgentClarificationPagerState(run.overlayState.pendingUserInput!!).withAnswer("q", "答案"),
        )
        present(run)
        invoke("ensureOverlayVisible")
        pump()
        val capsule = hostField("capsuleView") as View
        val glow = hostField("touchProxyView") as View
        val dispatcher = CountingBackInvokedDispatcher()
        setField("resultCardBack", dispatcher to OnBackInvokedCallback {})
        setForeground(true)
        pump()
        assertEquals(1, dispatcher.unregisterCount)
        listOf("capsuleView", "touchProxyView", "resultCardView", "stageParams", "touchProxyParams", "resultCardParams", "resultCardBack").forEach {
            assertNull(it, hostField(it))
        }
        assertFalse(capsule.isAttachedToWindow)
        assertFalse(glow.isAttachedToWindow)
        assertSame(run, field("displayedRun"))
        assertEquals("request", run.overlayState.pendingUserInput?.id)
        assertEquals("答案", run.interactionDraft.clarificationState?.answers?.get("q"))
        assertTrue(run.overlayRequested)
        assertFalse(run.session.isTerminal)
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun backgroundRestoresPendingInputEvenWithoutPreviousRevealRequest() = withRecomposerPolicy { pump ->
        val run = run("pending")
        run.overlayState = waiting("request")
        present(run)
        setForeground(true)
        pump()
        setForeground(false)
        pump()
        assertNotNull(hostField("capsuleView"))
        assertNotNull(hostField("touchProxyView"))
        assertNull(hostField("resultCardView"))
        assertTrue(expanded().value)
        assertEquals(0, (hostField("stageParams") as WindowManager.LayoutParams).flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
    }

    @Test
    fun backgroundRestoresExpandedControlsAndSupplementDraft() = withRecomposerPolicy { pump ->
        val run = run("draft")
        val control = gui.openRun(run.runId, run.session.controller)
        control.withAction { }
        pump()
        invokeHost("toggleCapsule")
        pump()
        setForeground(true)
        pump()
        setForeground(false)
        pump()
        assertEquals(stageViewport().heightPx, (hostField("stageParams") as WindowManager.LayoutParams).height)
        assertTrue(expanded().value)
        run.interactionDraft = AgentOverlayInteractionDraft(supplementText = "补充草稿", supplementMode = true)
        val old = hostField("capsuleView")
        setForeground(true)
        pump()
        setForeground(false)
        pump()
        assertNotSame(old, hostField("capsuleView"))
        assertEquals("补充草稿", run.interactionDraft.supplementText)
        val params = hostField("stageParams") as WindowManager.LayoutParams
        assertEquals(stageViewport().heightPx, params.height)
        assertEquals(0, params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        control.close()
    }

    @Test
    fun backgroundDoesNotRestoreTextOnlyRunWithoutOverlayRequest() = withRecomposerPolicy { pump ->
        val run = run("text")
        present(run)
        setForeground(true)
        pump()
        setForeground(false)
        pump()
        assertNull(hostField("capsuleView"))
        assertNull(hostField("touchProxyView"))
        assertNull(hostField("resultCardView"))
        assertFalse(run.session.isTerminal)
    }

    @Test
    fun backgroundClarificationAloneDoesNotShowResultCardOnSuccessOrFailure() = withRecomposerPolicy { pump ->
        for (ok in listOf(true, false)) {
            val run = run("clarify-$ok")
            val request = waiting("request-$ok").pendingUserInput!!
            event(run, AgentEvent.UserInputRequested(request))
            pump()
            assertNotNull(hostField("capsuleView"))
            event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(request.id, mapOf("q" to "答案"))))
            pump()
            complete(run, ok)
            pump()
            assertNull(hostField("resultCardView"))
            assertNull(run.overlayState.pendingUserInput)
            assertEquals(AgentOverlayInteractionDraft.Empty, run.interactionDraft)
            assertFalse(run.overlayRequested)
        }
    }

    @Test
    fun backgroundTextOnlyCompletionDoesNotShowResultCard() = withRecomposerPolicy { pump ->
        val run = run("text")
        present(run)
        complete(run, true)
        pump()
        assertNull(hostField("resultCardView"))
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun answeredClarificationRemovesTemporaryWindowsAndDoesNotRestoreThemInBackground() = withRecomposerPolicy { pump ->
        val run = run("temporary-clarify")
        val request = waiting("request").pendingUserInput!!
        event(run, AgentEvent.UserInputRequested(request))
        pump()
        val capsule = hostField("capsuleView") as View
        val glow = hostField("touchProxyView") as View
        event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(request.id, mapOf("q" to "答案"))))
        pump()
        assertFalse(capsule.isAttachedToWindow)
        assertFalse(glow.isAttachedToWindow)
        assertNull(hostField("capsuleView"))
        assertFalse(run.overlayRequested)
        assertTrue(registry.contains(run))

        setForeground(true)
        pump()
        setForeground(false)
        pump()
        assertNull(hostField("capsuleView"))
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun releasedGuiBeforeClarificationDoesNotKeepOrRestoreAmbientWindows() = withRecomposerPolicy { pump ->
        val run = run("released-gui")
        val control = gui.openRun(run.runId, run.session.controller)
        control.withAction { }
        pump()
        assertNotNull(hostField("touchProxyView"))
        control.close()
        pump()
        assertNull(gui.state.value.ownerRunId)
        assertNull(hostField("touchProxyView"))

        val request = waiting("question").pendingUserInput!!
        event(run, AgentEvent.UserInputRequested(request))
        pump()
        val glow = hostField("touchProxyView") as View
        val capsule = hostField("capsuleView") as View
        event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(request.id, mapOf("q" to "答案"))))
        pump()
        assertFalse(glow.isAttachedToWindow)
        assertFalse(capsule.isAttachedToWindow)
        setForeground(true)
        pump()
        setForeground(false)
        pump()
        assertNull(hostField("capsuleView"))
        assertNull(hostField("touchProxyView"))
        assertTrue(registry.contains(run))
    }

    @Test
    fun answeredClarificationRestoresPreviousExpansionAndWindowFlags() = withRecomposerPolicy { pump ->
        val run = run("existing-capsule")
        val control = gui.openRun(run.runId, run.session.controller)
        control.withAction { }
        present(run)
        invoke("ensureOverlayVisible")
        pump()
        val capsule = hostField("capsuleView") as View
        val params = hostField("stageParams") as WindowManager.LayoutParams
        for (wasExpanded in listOf(false, true)) {
            run.capsuleExpanded = wasExpanded
            expanded().value = wasExpanded
            invokeHost("setCapsuleInputMode", Boolean::class.javaPrimitiveType!! to false)
            val request = waiting("request-$wasExpanded").pendingUserInput!!
            event(run, AgentEvent.UserInputRequested(request))
            pump()
            assertTrue(expanded().value)
            event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(request.id, mapOf("q" to "答案"))))
            pump()
            assertSame(capsule, hostField("capsuleView"))
            assertTrue(capsule.isAttachedToWindow)
            assertEquals(wasExpanded, expanded().value)
            assertTrue(params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
            assertEquals(!wasExpanded, params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
            assertEquals(stageViewport().heightPx, params.height)
        }
        control.close()
    }

    @Test
    fun clarificationAnsweredInForegroundDoesNotCreateOverlayWhenLeavingEta() = withRecomposerPolicy { pump ->
        val run = run("foreground-clarify")
        setForeground(true)
        pump()
        val request = waiting("request").pendingUserInput!!
        event(run, AgentEvent.UserInputRequested(request))
        pump()
        assertNull(hostField("capsuleView"))
        event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(request.id, mapOf("q" to "答案"))))
        pump()
        setForeground(false)
        pump()
        assertNull(hostField("capsuleView"))
        assertFalse(run.overlayRequested)
    }

    @Test
    fun guiOwnershipWaitsForSuccessfulEntryDismissalBeforeShowingOverlay() = withRecomposerPolicy { pump ->
        val run = run("external-owner", dismissEntrySurface = true)
        val control = gui.openRun(run.runId, run.session.controller)
        try {
            control.withAction { }
            pump()
            assertNull("StateFlow ownership alone must not reveal the entry overlay", hostField("capsuleView"))

            event(run, AgentEvent.GuiControlChanged(GuiControlStatus.Acquired), entrySurfaceReady = false)
            pump()
            assertNull(hostField("capsuleView"))
            assertFalse(run.overlayRequested)
            event(run, AgentEvent.ToolFinished(1, "tap", "tap", "entry dismissal failed", 0, 0, success = false))
            pump()
            assertNull(hostField("capsuleView"))
            assertFalse(run.hasExecutedForegroundTool)

            event(run, AgentEvent.GuiControlChanged(GuiControlStatus.Acquired), entrySurfaceReady = true)
            pump()
            assertNotNull(hostField("capsuleView"))
        } finally {
            control.close()
        }
    }

    @Test
    fun terminalCapturedRunSupplementDoesNotStartNewTask() {
        val run = run("finished")
        present(run)
        run.session.complete(AgentRuntimeWire.RunResult(run.runId, true, "完成"))
        registry.finish(run.runId, run.session)
        assertFalse(invoke("requestSupplement", String::class.java to run.runId, String::class.java to "迟到的旧回调") as Boolean)
        assertTrue(registry.all().isEmpty())
        assertNull(hostField("capsuleView"))
    }

    @Test
    fun foregroundOperationAfterClarificationStillShowsDismissibleResultCard() = withRecomposerPolicy { pump ->
        val run = run("clarify-result")
        val request = waiting("request").pendingUserInput!!
        event(run, AgentEvent.UserInputRequested(request))
        event(run, AgentEvent.UserInputAnswered(AgentUserInputAnswer(request.id, mapOf("q" to "答案"))))
        event(run, AgentEvent.ToolFinished(1, "alarm", "set_alarm", "完成", 0, 0, success = true))
        pump()
        complete(run, true)
        pump()
        assertNotNull(hostField("resultCardView"))
        assertNull(field("lastGuiOwnerRunId"))
        invoke("dismissResult", RuntimeRunRegistry.Run::class.java to run)
        pump()
        assertNull(hostField("resultCardView"))
        assertNull(field("displayedRun"))
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun resultCardSuppressesLiveUpdateUntilDismissed() = withRecomposerPolicy { pump ->
        val completed = run("gui-result").apply { hasExecutedForegroundTool = true }
        val background = run("background")
        val suppression = AgentExecutionService::class.java.getDeclaredField("suppressLiveUpdate")
            .apply { isAccessible = true }
        present(completed)
        invoke("publishExecutionState")
        ShadowLooper.idleMainLooper()
        assertFalse(suppression.getBoolean(null))

        invoke("requestStop", String::class.java to completed.runId)
        assertTrue(completed.session.controller.isCancelled)
        assertTrue(suppression.getBoolean(null))
        assertNull(hostField("resultCardView"))

        complete(completed, false)
        pump()
        val card = hostField("resultCardView") as View
        assertTrue(card.isAttachedToWindow)
        assertTrue(completed.isEnding)
        assertTrue(suppression.getBoolean(null))
        invoke("publishExecutionState")
        ShadowLooper.idleMainLooper()
        assertTrue(suppression.getBoolean(null))

        invoke("dismissResult", RuntimeRunRegistry.Run::class.java to completed)
        assertFalse(card.isAttachedToWindow)
        assertNull(hostField("resultCardView"))
        assertFalse(suppression.getBoolean(null))
        assertTrue(registry.contains(background))
    }

    @Test
    fun clarificationCanDisplayWithoutAcquiringGuiControl() = withRecomposerPolicy { pump ->
        val run = run("clarify")
        event(run, AgentEvent.UserInputRequested(waiting("request").pendingUserInput!!))
        pump()
        assertNull(gui.state.value.ownerRunId)
        assertSame(run, field("displayedRun"))
        assertNotNull(hostField("capsuleView"))
    }

    @Test
    fun guiOwnerPreemptsClarificationAndReleaseRestoresItsOwnDraft() = withRecomposerPolicy { pump ->
        val clarify = run("clarify")
        event(clarify, AgentEvent.UserInputRequested(waiting("request").pendingUserInput!!))
        pump()
        clarify.interactionDraft = clarify.interactionDraft.copy(
            supplementText = "Clarify 的草稿",
            clarificationState = clarify.interactionDraft.clarificationState!!.withAnswer("q", "原答案"),
        )
        val owner = run("gui")
        owner.interactionDraft = AgentOverlayInteractionDraft(supplementText = "GUI 的草稿")
        val control = gui.openRun(owner.runId, owner.session.controller) {
            event(owner, AgentEvent.GuiControlChanged(it))
        }
        control.withAction { }
        pump()
        assertSame(owner, field("displayedRun"))
        event(clarify, AgentEvent.UserInputRequested(clarify.overlayState.pendingUserInput!!))
        pump()
        assertSame(owner, field("displayedRun"))
        assertEquals("GUI 的草稿", owner.interactionDraft.supplementText)
        control.close()
        pump()
        assertSame(clarify, field("displayedRun"))
        assertEquals("原答案", clarify.interactionDraft.clarificationState?.answers?.get("q"))
        assertEquals("Clarify 的草稿", clarify.interactionDraft.supplementText)
    }

    @Test
    fun anotherRunCompletionDoesNotClearDisplayedDraftOrReplaceGuiOwner() = withRecomposerPolicy { pump ->
        val owner = run("owner")
        owner.interactionDraft = AgentOverlayInteractionDraft(supplementText = "保留", supplementMode = true)
        val control = gui.openRun(owner.runId, owner.session.controller) { event(owner, AgentEvent.GuiControlChanged(it)) }
        control.withAction { }
        pump()
        val other = run("other")
        other.overlayState = waiting("other-request")
        complete(other, true)
        pump()
        assertSame(owner, field("displayedRun"))
        assertEquals("保留", owner.interactionDraft.supplementText)
        assertTrue(owner.interactionDraft.supplementMode)
        assertNull(other.overlayState.pendingUserInput)
        assertEquals(AgentOverlayInteractionDraft.Empty, other.interactionDraft)
        assertNull(hostField("resultCardView"))
        control.close()
    }

    @Test
    fun steerTargetsHiddenRunAndRejectsUnknownRunWithoutChangingDisplayedDraft() {
        val hidden = run("hidden")
        val shown = run("shown")
        shown.interactionDraft = AgentOverlayInteractionDraft(supplementText = "保留草稿")
        present(shown)
        val responses = mutableListOf<Bundle>()
        val reply = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                assertEquals(AgentRuntimeWire.MSG_STEER_RESPONSE, message.what)
                responses += message.data
            }
        })
        invoke(
            "steerRun",
            Bundle::class.java to AgentRuntimeWire.steerBundle(hidden.runId, "只发给 hidden"),
            Messenger::class.java to reply,
        )
        invoke(
            "steerRun",
            Bundle::class.java to AgentRuntimeWire.steerBundle("stale", "错误"),
            Messenger::class.java to reply,
        )
        ShadowLooper.idleMainLooper()
        assertEquals(listOf(hidden.runId, "stale"), responses.map(AgentRuntimeWire::runIdFromBundle))
        assertEquals(listOf(true, false), responses.map(AgentRuntimeWire::steerAcceptedFromBundle))
        assertEquals(1, AgentRuntimeWire.steerSupplementIndexFromBundle(responses.first()))
        assertEquals("只发给 hidden", hidden.session.controller.pollSteeringMessage())
        assertNull(shown.session.controller.pollSteeringMessage())
        assertEquals("保留草稿", shown.interactionDraft.supplementText)
    }

    @Test
    fun clarificationAnswerValidatesRunAndRequestWithoutClearingAnotherRunDraft() {
        val waitingRun = run("waiting")
        val shown = run("shown")
        shown.interactionDraft = AgentOverlayInteractionDraft(supplementText = "保留草稿")
        present(shown)
        val request = waiting("request").pendingUserInput!!
        val ready = CountDownLatch(1)
        val worker = thread { waitingRun.session.controller.awaitUserInput(request) { ready.countDown() } }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val answer = AgentUserInputAnswer("request", mapOf("q" to "答案"))
            assertFalse(invoke("answerRunUserInput", String::class.java to shown.runId, AgentUserInputAnswer::class.java to answer) as Boolean)
            assertFalse(invoke("answerRunUserInput", String::class.java to waitingRun.runId, AgentUserInputAnswer::class.java to answer.copy(requestId = "old")) as Boolean)
            assertTrue(invoke("answerRunUserInput", String::class.java to waitingRun.runId, AgentUserInputAnswer::class.java to answer) as Boolean)
            assertFalse(invoke("answerRunUserInput", String::class.java to waitingRun.runId, AgentUserInputAnswer::class.java to answer) as Boolean)
            assertEquals("保留草稿", shown.interactionDraft.supplementText)
        } finally {
            waitingRun.session.controller.cancel()
            worker.join(5_000)
        }
        assertFalse(worker.isAlive)
    }

    private fun run(id: String, dismissEntrySurface: Boolean = false): RuntimeRunRegistry.Run {
        val request = AgentRuntimeWire.RunRequest(
            runId = id, prompt = "测试",
            config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "test", model = "test", systemPrompt = ""),
            images = emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff(id, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, id, dismissEntrySurface),
        )
        return (registry.admit(request) { RuntimeRunRegistry.Run(request, AgentRuntimeSession(id)) }
            as RuntimeRunRegistry.Admission.Accepted).run.also { it.prepared(request) }
    }

    private fun waiting(id: String) = AgentOverlayState(
        phase = AgentOverlayPhase.RUNNING, status = AgentOverlayStatus.WaitingForUser,
        pendingUserInput = AgentUserInputRequest(id, listOf(AgentUserInputQuestion("q", "问题"))),
    )

    private fun present(run: RuntimeRunRegistry.Run) {
        invoke("bindDisplayedRun", RuntimeRunRegistry.Run::class.java to run)
        @Suppress("UNCHECKED_CAST")
        val state = hostField("state") as MutableState<AgentOverlayState>
        state.value = run.overlayState
    }

    private fun event(run: RuntimeRunRegistry.Run, event: AgentEvent, entrySurfaceReady: Boolean = true) {
        invoke("handleAcceptedRunEvent", RuntimeRunRegistry.Run::class.java to run, AgentEvent::class.java to event,
            Boolean::class.javaPrimitiveType!! to entrySurfaceReady)
    }

    private fun complete(run: RuntimeRunRegistry.Run, ok: Boolean) {
        val result = AgentRuntimeWire.RunResult(run.runId, ok, if (ok) "完成" else "", if (ok) null else "失败")
        run.session.complete(result)
        registry.finish(run.runId, run.session)
        invoke("postTerminalOverlay", RuntimeRunRegistry.Run::class.java to run, AgentRuntimeWire.RunResult::class.java to result)
        ShadowLooper.idleMainLooper()
    }

    @Suppress("UNCHECKED_CAST")
    private fun expanded() = hostField("capsuleExpanded") as MutableState<Boolean>
    private fun stageViewport() = (invokeHost("getSpatialState") as AgentOverlaySpatialState).viewport

    private fun setForeground(visible: Boolean) {
        MainActivity::class.java.getDeclaredField("isInForeground").apply { isAccessible = true }.setBoolean(null, visible)
        AgentRuntimeService.onEtaUiVisibilityChanged()
    }

    private fun hostField(name: String): Any? = service.overlayHost.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(service.overlayHost)

    private fun field(name: String): Any? = service.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(service)
    private fun capsuleHasAction(label: Int): Boolean {
        val view = hostField("capsuleView") as ComposeView
        val bitmap = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
        } finally {
            bitmap.recycle()
        }
        val ownerView = view.getChildAt(0)
        val owner = ownerView.javaClass.getMethod("getSemanticsOwner").invoke(ownerView) as SemanticsOwner
        fun containsAction(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(service.getString(label)) == true ||
                node.children.any(::containsAction)
        return containsAction(owner.unmergedRootSemanticsNode)
    }
    private fun setField(name: String, value: Any?) = service.overlayHost.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(service.overlayHost, value)
    private fun invokeHost(name: String, vararg args: Pair<Class<*>, Any?>): Any? = service.overlayHost.javaClass
        .getDeclaredMethod(name, *args.map { it.first }.toTypedArray()).apply { isAccessible = true }
        .invoke(service.overlayHost, *args.map { it.second }.toTypedArray())

    private fun invoke(name: String, vararg args: Pair<Class<*>, Any?>): Any? = service.javaClass
        .getDeclaredMethod(name, *args.map { it.first }.toTypedArray()).apply { isAccessible = true }
        .invoke(service, *args.map { it.second }.toTypedArray())

    private class CountingBackInvokedDispatcher : OnBackInvokedDispatcher {
        var unregisterCount = 0
        override fun registerOnBackInvokedCallback(priority: Int, callback: OnBackInvokedCallback) = Unit
        override fun unregisterOnBackInvokedCallback(callback: OnBackInvokedCallback) { unregisterCount++ }
    }

    private object testPolicy : InfiniteAnimationPolicy {
        override suspend fun <R> onInfiniteOperation(block: suspend () -> R): R =
            throw CancellationException("Infinite animation disabled for functional Robolectric test")
    }
    private object testMotionDurationScale : MotionDurationScale { override val scaleFactor = 0f }

    private fun withRecomposerPolicy(block: (pump: () -> Unit) -> Unit) {
        val dispatcher = Handler(Looper.getMainLooper()).asCoroutineDispatcher("overlay-test").immediate
        val clock = BroadcastFrameClock()
        var nanos = 0L
        val originalFrameDelay = ShadowChoreographer.getFrameDelay()
        val originalPaused = ShadowChoreographer.isPaused()
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        ShadowChoreographer.setPaused(false)
        val pump = {
            repeat(80) {
                Snapshot.sendApplyNotifications()
                ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
                Snapshot.sendApplyNotifications()
                ShadowLooper.idleMainLooper()
                nanos += 16_000_000L
                clock.sendFrame(nanos)
                ShadowLooper.idleMainLooper()
                // 共享主题的移动内容在布局时展开，系统浮层的测试宿主需主动完成布局。
                val view = hostField("capsuleView") as? ComposeView
                val params = hostField("stageParams") as? WindowManager.LayoutParams
                if (view != null && params != null) {
                    val width = params.width.takeIf { it > 0 } ?: service.resources.displayMetrics.widthPixels
                    val height = params.height.takeIf { it > 0 } ?: service.resources.displayMetrics.heightPixels
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, if (params.height > 0) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST),
                    )
                    view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                }
            }
            Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper()
        }
        try {
            WindowRecomposerPolicy.withFactory(WindowRecomposerFactory { root ->
                root.createLifecycleAwareWindowRecomposer(coroutineContext = dispatcher + testPolicy + clock + testMotionDurationScale)
            }) { block(pump) }
        } finally {
            invoke("removeOverlayWindows")
            ShadowChoreographer.setFrameDelay(originalFrameDelay)
            ShadowChoreographer.setPaused(originalPaused)
        }
    }
}
