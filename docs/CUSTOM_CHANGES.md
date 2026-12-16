# Eta custom 差异

当前基线为 `Mangi-11/Eta` 的 `main`，固定提交 `2e2b81f55d920a92bc48d6b99aa6991eeaefd9ac`。相对 `0fbbd4b0b1a3559815bbc3f2cb830db529775e95` 新增 22 个上游提交，应用版本升至 4.0.2。同步前的 custom 为 `8b9f9dc31570f9b76d040e8eed2ab6e47f036e79`，保存在 `codex/backup-custom-before-sync-20261216-2e2b81f5`。

本轮合入浏览器伴随分屏、会话与逐步骤用量投影、流式历史分页、模型请求体及输出上限覆写，以及手势绘制与胶囊贴边透明度修正。上轮的 MCP OAuth 2.1、Miuix 安全输入框和 MCP 按需工具目录继续沿用上游实现。

| 上游实现 | custom 保留的差异 |
| --- | --- |
| `ec8d78c5` 的聊天浏览器舞台、平板伴随分屏和实时轨迹。 | 澄清卡片留在输入区上方；待回答时使用上游的输入区冲突条件将手机端浏览器舞台缩成小胶囊。保留 Steer 设置及提交回执。普通网页链接继续走 Android Custom Tabs。 |
| `72a08c84` 的独立会话统计、逐步用量与消息回放。 | 单独投影澄清问题和答案；运行结束时同步清除待答状态、提交状态与在途用量。 |
| `d9102fcb` 的 chroot 工作区准备、分阶段挂载诊断与 PRoot 错误区分。 | 复用上游启动和诊断路径，进入来宾系统后再按设置更新大陆镜像或官方源。 |
| `fdd71fe8` 的 Live Update 模板使用模型名、当前动作和状态词。 | 沿用上游通知字段，随上游移除旧计时字段。结果卡挂载前仍在主线程同步撤销通知提升，后台完成或异常中断仍发独立结果通知。 |
| `f1227440` 的标准 Live Update 模板。 | 删除 ColorOS 专用的 `ProgressStyle` 提升模板。后台完成或异常中断仍发独立结果通知，可回到对应会话。 |
| `a1eacda2` 统一胶囊、结果卡、GUI 控制和收尾阶段的 Live Update 互斥。 | 复用 `shouldSuppressLiveUpdate`、`markFinalizing` 和关闭结果卡后的并发任务刷新。保留主线程在挂卡前撤销提升、拆窗后再恢复的时序。 |
| `7b09ffd9` 以全屏视觉舞台和触控代理实现拖拽、磁吸和贴边半隐。 | 澄清与补充输入接入同一舞台，草稿、提交目标和展开状态仍随各 run 保存。 |
| `6d293584` 将 Vertex / Gemini GenerateContent 的工具结果与插话分为独立回合，按原调用顺序提交整批工具结果，并保留压缩后的当前工具链。 | 采用上游序列化，移除 `a4b713e1` 增加的 `tool_result` / `user_supplements` 包装及旧格式断言。保留 Gemini Interactions 的插话顺序回归。 |
| `a37445a0` 为 Linux 交互控制台优先选择 Bash，并设置 `SHELL` 与 `TERM`。 | chroot 和 PRoot 在启动所选 shell 前仍应用大陆镜像或官方源设置。命令模式继续使用 `/bin/sh -lc`。 |
| `c623e39e` 用同构子智能体替代角色目录，并新增按子任务取消。 | 保留上游子任务模型，替换旧 Profile 的澄清禁用逻辑。子任务仍不直接请求用户回答。Binder 消息 20 用于上游取消，澄清回答及回执使用 21、22。 |
| 4.0.1 根据可见工具生成系统提示，将设备与个人数据工具归并为领域工具，并增加失败后的重试入口。 | 澄清说明遵循同一可见工具集合，保留角色改写禁用澄清。浮层沿用上游领域工具的前台执行判定，并保留入口窗口校验。 |
| `1a36a162` 删除搜索建议 WebView，统一以回答引用源呈现。 | 随上游移除搜索建议参数与测试。设置中的用户点击外链仍走自有 Custom Tabs 入口。 |

上一次 `v4.0.0` 合并提交 `96aa7836` 通过 Debug 打包和测试源码编译，29 个定向 JVM/Robolectric 测试类共 366 项全部通过。Release Lint 完成，0 个错误、469 个警告、2 条提示。

主工作区先提交为 `afc7fafc85cbf9ed8c6af6fc8943333137d548f7`，随后合并上游。Breeno 助手接管与上游的 Breeno Memory 并存。接管保留小布明确传入的思考选项，未传入时采用上游迁移后的默认思考强度。Linux 环境的默认大陆镜像及官方源回退行为继续保留。

## 差异总览

| 范围 | 对照上游的能力 | custom 的增加或调整 |
| --- | --- | --- |
| 聊天页发送 | 运行中短按排队，长按和队列闪电可插话，含图消息可移到队首 | 两个插话入口受「中途插话」开关控制，关闭时队列闪电置灰 |
| 接收确认 | Runtime 返回接收确认和补充序号 | 插话项在等待确认时暂存，拒绝后恢复相对顺序，原任务收尾时跳过该项 |
| Clarify | 没有结构化 request_user_input 工具及问答卡片 | 提供结构化问题、选项、自由回答和分页；聊天页与运行胶囊共用卡片 |
| 交互控制 | 已有暂停、恢复、取消及 steering | 澄清等待与用户暂停独立，回答不解除暂停；校验 run、request 和问题 ID，拒绝过期或重复回答 |
| 交互设置 | 没有 custom 的两项交互开关 | 默认开启「中途插话」「不确定时问我」；Steer 读取当前开关，Clarify 在 run 开始时冻结 |
| 浮层生命周期 | 补充输入主要保存在组件本地状态 | Eta 前台保留虚拟屏微缩镜入口，澄清由聊天页承接。后台按 GUI 控制者、待答问题或暂停状态恢复浮层，Service 保存跨窗口重建的补充和澄清草稿 |
| 常亮 | 任务级开关控制 WakeLock、App 窗口及胶囊 View | 后台胶囊里的澄清卡也遵循该开关 |
| 历史与恢复 | 已有运行事件、checkpoint、归档及重连投影 | Clarify 请求和回答接入这些链路；历史编辑不把澄清回答误当成新用户任务 |
| 默认数字助理 | 目标为系统默认/OEM 时，检测到 Eta/Gemini 绑定就自动清理，不受自动设置开关控制 | 系统默认/OEM 保留现有绑定；关闭自动设置时不主动配置默认助理；仅在开关开启且目标为 Eta/Gemini 时自动配置 |

版本号、Manifest 权限和 CI 沿用上游。用户点击链接的 Custom Tabs 功能通过 AndroidX Browser 实现，开关与回退路径见 [应用内链接](IN_APP_LINKS.md)。本地 debug 签名 Release 是构建产物，不构成 custom 新增的生产签名策略。

## 与上游多会话运行的整合

运行登记与聊天运行状态使用上游的 `RuntimeRunRegistry` 和 `AgentRunStore`。Steer、Clarify、草稿及接收回执均归属于原 run 和会话，切换会话不会改变正在提交的交互目标。迟到的澄清回答和回执不会清理同会话后续问题的提交状态。

浮层优先跟随上游的实际 GUI 控制者，工具名称和参数生成不推断控制权。没有 GUI 控制者时，待回答的澄清可展示临时胶囊；交互草稿与展开状态由各 run 分别保存。澄清不自行取得 GUI 控制权，其他会话事件也不会覆盖当前 GUI 浮层。

多 run 查询与 Steer 沿用上游 Messenger 协议。Clarify 使用独立的回答和回执编号，运行事件沿用同一事件通道。

## 与 Subagent、虚拟屏的整合

Subagent 沿用上游的并发派发、独立配置和过程检视。子任务不直接向用户发起 Clarify；缺少条件时向父任务说明，再由父任务按当前 Clarify 开关提问。即使自定义子任务工具配置为 `*`，也不会提供 `request_user_input`，以免进入没有问答界面承接的等待。

虚拟屏保留微缩镜、展开画布、手动接管和主屏移交。出现 Clarify 时优先展示问答卡片，保留原来的展开状态；回答后仍持有 GUI 时恢复画布或收起布局。问答和补充输入期间暂停画布的高频预览，重新展示画布时恢复；隐藏窗口时也停止高频预览。窗口高度仍受可用屏幕空间约束。

Eta 在前台时，已通过入口校验的活跃 GUI 控制者可保留虚拟屏微缩镜供查看或接管。控制者自己提问时暂时撤窗，由聊天页承接，答完仍持有 GUI 时恢复；其他任务提问不会挤掉当前微缩镜。退到后台后，按入口校验、运行状态、GUI 控制权、待答问题和暂停状态恢复浮层。虚拟屏状态变化和 Activity 可见性通知共用这条恢复路径。

## 聊天页排队与 Steer

`370040df` 移除了独立的输入框闪电。聊天页通过长按主发送按钮或点队列闪电发起插话。

| 用户操作 | 上游 main | 当前 custom |
| --- | --- | --- |
| 短按主发送 ↑ | 空闲时发送草稿。运行中将文字和附件一起排到队尾 | 同上 |
| 运行中长按主发送 ↑ | 文字和文件引用尝试插入当前任务。含图片时整条排到队首 | 开启「中途插话」时尝试插话。关闭开关或消息含图片时，整条排到队首 |
| 运行中点击队列 ⚡ | 文字和文件引用尝试插入当前任务。含图片时点击闪电会将整条移到队首 | 开启插话且当前可提交时沿用上游行为。关闭插话、正在压缩上下文或已有交互正在提交时，闪电置灰 |
| 空闲时点击队列 ↑ | 立即发送所选队列项，可选择含图片的消息 | 同上，空闲发送独立于「中途插话」开关 |

两边都可以点击队列正文撤回编辑，撤回的文字接在输入框现有草稿后面，图片和文件引用一并合并。点击 `×` 移除该项。当前任务正常收尾并保存结果后会从队列取下一项，手动停止会保留剩余队列并结束本次自动续发。

文件引用沿用上游的文本编码和权限检查。插话由当前任务接收，当手头的模型请求及工具批次结束后，再交给同一任务的后续模型请求。接收回执确认运行服务已收下补充指令。

上游在等待接收回执时把插话项留在队首，接收失败后仍按普通队首消息处理。custom 的长按发送和队列闪电共用以下处理流程。

1. 等待接收确认时，将消息暂时移出可自动发送的队列，避免当前任务先结束、成功回执后到时重复发送。
2. 接收成功后将补充消息计入原任务。队列闪电的回执保留输入框中的最新草稿。
3. 接收失败时提示，并按原相对顺序放回队列，保留期间的其他队列修改。原任务收尾时跳过恢复的那一项，其他排队项仍可自动发送。恢复的消息可手动发送，也可由后续任务正常出队。

队列按钮按点击时的运行或空闲状态提交。任务已经结束时，过期的闪电操作会被丢弃。

## Clarify 与设置

`request_user_input` 每次允许 1～3 个问题，每题最多 4 个建议选项，支持单选、多选和自由文本。聊天页与胶囊共用 `AgentClarificationCard`，多题按页填写，保留前面各题的答案与选项。

澄清期间后续模型请求和工具批次等待回答。Steer 队列、澄清等待、用户暂停分别管理：回答不会自动解除用户暂停，取消会结束等待并拒绝后续答案。控制消息核对 run ID、request ID 和完整问题 ID 集合；过期、重复或错误请求不会被接收为新任务。

两项本地开关均位于「设置 → 工具」，默认开启，可在无 Root 或 LSPosed 的环境使用。

- `AGENT_STEER_ENABLED`（中途插话）：提交时读取最新值，同时控制主发送长按、队列闪电及浮层 Steer。关闭后短按正常排队，长按将消息排到队首。
- `AGENT_CLARIFY_ENABLED`（不确定时问我）：在 run 开始时冻结，修改对新任务生效；关闭后不向模型公开澄清工具。手动压缩复用聊天的工具定义以命中缓存，摘要请求禁止调用工具。角色回复改写不公开该工具。

OAuth/语音入口重建模型配置时保留入口冻结的 `clarifyEnabled`，随后仍与 Runtime 权限取交集，避免换配置时意外重新启用或关闭澄清。

澄清请求与回答进入 Binder、运行事件、checkpoint、归档及 session 重连回放。重连投影清理旧的澄清状态以避免重复；历史编辑寻找用户轮次边界时跳过澄清答案。进程死亡沿用原有中断恢复策略，不假装仍有活动的澄清等待，也不重放工具。

对话分支采用上游的完整上下文及工具闭合检查。Clarify 问题和回答仍属于原轮次，不把问题卡片或此前的过渡正文当成已完成回复；分支复制与再次分支时保留澄清 ID 前缀，最终回答可正常作为分支边界。

## 浮层、草稿和常亮

进入 Eta 前台后，用户可以在聊天页回答澄清，虚拟屏微缩镜的显示条件见上节。回到后台时，澄清可以独立触发展开胶囊。回答后，仍持有 GUI 的任务恢复澄清前的展开状态，已释放 GUI 的任务移除临时窗口。仅在后台回答过问题的任务结束时不会因此弹出结果卡；执行过前台操作的任务仍可在后台展示结果卡，点击可回到会话。

浮层草稿由 RuntimeRunRegistry.Run 持有，保存补充文字、补充输入模式、Clarify 答案、多选及页码。移除旧 ComposeView 后会创建新实例，组件本地 remember 不能跨该边界；仅设置 SavedStateRegistryOwner 也不能替代保存与恢复交接。因此保留这份纯数据内存状态，无需新增持久化机制或状态容器。新 run、终态及 Service 销毁时清空，旧窗口回调按 run/request ID 拒绝；新 run 同时恢复普通胶囊焦点与高度。

该草稿不承诺跨进程死亡保存，也不与主聊天输入框自动同步。

聊天页和后台胶囊都遵循「运行期间保持屏幕常亮」。关闭开关后，显示澄清卡时屏幕也可以按系统设置休眠。

## 默认数字助理：保留用户选择

实现入口为 `AssistantBinding` 和 `AssistantManager`；当前相对上游仍有以下行为差异：

| Eta 设置 | 当前行为 |
| --- | --- |
| 长按电源键目标为「系统默认/OEM」，自动设置开启或关闭 | 保留系统现有默认助理，不自动清空绑定，也不自动恢复原厂助理 |
| 目标为 Eta/Gemini，自动设置关闭 | 保留系统现有默认助理，由用户在系统设置中管理 |
| 目标为 Eta/Gemini，自动设置开启 | 沿用上游自动配置、校验和刷新对应默认助理的行为 |

删除 OEM 恢复分支及其专用清理代码。设置变化、系统启动完成、用户解锁或切换，以及配置异步回调均不会再因目标为 OEM 而清空 `assistant`、`voice_interaction_service` 或 ASSISTANT Role。用户手动设置的 Gemini 也不会被该分支清理；如需切回原厂助理，需在系统设置中手动选择。

配置期间切到 OEM 或关闭自动设置后，回调会停止后续配置；已经发给 Android 的 Role 请求无法取消，本修改不承诺撤销已发出的请求。开启自动设置且目标为 Eta/Gemini 时，原有强制刷新中临时清空再写回 Secure 配置的行为保留。电源键唤起、HyperOS 去重和助理浮窗合并沿用上游。

`AssistantBindingTest` 覆盖各目标与开关组合、切到 OEM 后的失效判断、配置任务合并及 HyperOS 设置覆写。

## 主要代码入口与验证边界

| 职责 | 入口 |
| --- | --- |
| 聊天发送、队列 Steer、接收确认和失败恢复 | [AgentAppState](../app/src/main/kotlin/io/github/mangi/eta/ui/state/AgentAppState.kt)、[AgentChatInputBar](../app/src/main/kotlin/io/github/mangi/eta/ui/components/chat/AgentChatInputBar.kt)、[AgentChatQueueStrip](../app/src/main/kotlin/io/github/mangi/eta/ui/components/chat/AgentChatQueueStrip.kt)、[AgentMessageQueueReducer](../app/src/main/kotlin/io/github/mangi/eta/ui/state/AgentMessageQueueReducer.kt) |
| 澄清工具及控制 | [AgentInteractionToolCatalog](../app/src/main/kotlin/io/github/mangi/eta/agent/model/catalog/AgentInteractionToolCatalog.kt)、[AgentLoop](../app/src/main/kotlin/io/github/mangi/eta/agent/model/AgentLoop.kt)、[AgentRunController](../app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRunController.kt)、[AgentUserInput](../app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentUserInput.kt) |
| 共用卡片和分页 | [AgentClarificationCard](../app/src/main/kotlin/io/github/mangi/eta/ui/components/AgentClarificationCard.kt)、[AgentClarificationPager](../app/src/main/kotlin/io/github/mangi/eta/ui/components/AgentClarificationPager.kt) |
| 窗口与服务草稿 | [AgentRuntimeService](../app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeService.kt)、[AgentOverlayInteractionDraft](../app/src/main/kotlin/io/github/mangi/eta/agent/overlay/AgentOverlayInteractionDraft.kt)、[AgentRuntimeOverlayHost](../app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeOverlayHost.kt) |
| 配置冻结与权限 | [AgentRuntimeRequestConfigResolver](../app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeRequestConfigResolver.kt)、[AgentRuntimePolicy](../app/src/main/kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimePolicy.kt)、[Prefs](../app/src/main/kotlin/io/github/mangi/eta/config/Prefs.kt) |
| 默认数字助理配置 | [AssistantBinding](../app/src/main/kotlin/io/github/mangi/eta/hook/system/AssistantBinding.kt)、[AssistantManager](../app/src/main/kotlin/io/github/mangi/eta/hook/system/AssistantManager.kt)、[AssistantBindingTest](../app/src/test/kotlin/io/github/mangi/eta/hook/system/AssistantBindingTest.kt) |

移除输入框闪电的提交 `370040df` 通过 `:app:testDebugUnitTest` 的 5 个定向测试类，共 120 项。覆盖长按发送、队列闪电置灰、关闭开关后优先排队、插话失败恢复及任务结束与回执到达的先后顺序。

上述验证范围为本地构建、Robolectric 和模拟 Binder。真机 OEM 行为、实际跨进程交互及模型端到端流程仍待设备验证。
