package io.github.mangi.eta.agent.overlay

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.GuiControlStatus
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.tool.AgentToolRequirements

/** 浮窗跟随实际手机操作权或等待用户回答；模型生成工具参数不表示已经可以操作前台。 */
internal object AgentOverlayVisibilityPolicy {
    fun shouldRevealFor(event: AgentEvent): Boolean = when (event) {
        is AgentEvent.GuiControlChanged -> event.status == GuiControlStatus.Acquired
        is AgentEvent.ToolFinished -> isForegroundOperationTool(event.name)
        is AgentEvent.ToolImagesAttached -> isForegroundOperationTool(event.toolName)
        else -> false
    }

    fun shouldShowResultCard(
        hasExecutedForegroundTool: Boolean,
        appVisible: Boolean,
    ): Boolean = !appVisible && hasExecutedForegroundTool

    fun shouldDismissEntrySurfaceFor(event: AgentEvent): Boolean = when (event) {
        is AgentEvent.UserInputRequested -> true
        is AgentEvent.GuiControlChanged -> event.status == GuiControlStatus.Acquired
        else -> false
    }

    internal fun isForegroundOperationTool(name: String?): Boolean =
        AgentToolRequirements.requiresGuiControl(name)

    internal fun requiresEntrySurfaceDismissal(name: String?): Boolean =
        AgentToolRequirements.requiresGuiControl(name) || AgentToolRequirements.hasForegroundIntentFallback(name)

    internal fun shouldRecordForegroundExecution(
        event: AgentEvent,
        entrySurfaceReady: Boolean,
        usedGuiOverlay: Boolean = false,
    ): Boolean = entrySurfaceReady && event is AgentEvent.ToolFinished &&
        event.success != false &&
        (requiresEntrySurfaceDismissal(event.name) || (usedGuiOverlay && event.name == AgentConsolidatedTools.ALARM.name))

    /**
     * 决定是否撤销执行通知的 Live Update（灵动岛 / 流体云）提升，仅保留普通前台通知：
     * - Eta 浮层（运行胶囊、结果弹框、虚拟屏）或活动 GUI 控制权在场时，始终与系统顶栏胶囊互斥；
     * - 已进入前台 GUI 展示渠道或正在收尾提交的 run，不再在释放胶囊与结果弹框衔接的空窗期回弹灵动岛；
     * - 仅有静默定时任务在跑时同样不申请提升。
     */
    internal fun shouldSuppressLiveUpdate(
        capsuleVisible: Boolean,
        resultCardVisible: Boolean,
        virtualDisplayActive: Boolean,
        hasActiveGuiOwner: Boolean,
        allActiveRunsSilent: Boolean,
        targetRunUsedGuiOverlay: Boolean,
        targetRunFinalizing: Boolean,
    ): Boolean = capsuleVisible ||
        resultCardVisible ||
        virtualDisplayActive ||
        hasActiveGuiOwner ||
        allActiveRunsSilent ||
        targetRunUsedGuiOverlay ||
        targetRunFinalizing
}
