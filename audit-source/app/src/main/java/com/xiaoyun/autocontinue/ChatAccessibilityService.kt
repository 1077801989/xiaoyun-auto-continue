package com.xiaoyun.autocontinue

import android.accessibilityservice.AccessibilityService
import android.graphics.Path
import android.accessibilityservice.GestureDescription
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class ChatAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var enabled = false
        @Volatile var chatGptVisible = false
        @Volatile private var activeService: ChatAccessibilityService? = null
        fun isConnected(): Boolean = activeService != null

        fun onVisualAnalysisUpdated() { activeService?.requestImmediatePollInternal() }

        /** Ask an already-connected service to check immediately after the user starts automation. */
        fun requestImmediatePoll() {
            activeService?.requestImmediatePollInternal()
        }
        fun allowRetryAfterUserReview() { activeService?.allowRetryAfterUserReviewInternal() }
        fun confirmPendingSentByUser() { activeService?.confirmPendingSentByUserInternal() }
        fun discardPendingNotSentByUser() { activeService?.discardPendingNotSentByUserInternal() }

        private const val CHATGPT_PACKAGE = "com.openai.chatgpt"
        private const val POLL_MS = 850L
        private const val GENERATING_POLL_MS = 450L
        private const val STABLE_MS = 1800L
        private const val CONTINUE_TEXT = "继续"
        private const val HANDOFF = "请回忆并延续刚才的聊天。请恢复之前讨论的目标、重要要求、已经完成的工作、当前进度、未解决问题和下一步任务。不要从头开始；在恢复后继续之前的工作。如果你无法读取旧聊天内容，请明确说明，不要编造记忆。"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastSnapshot: String? = null
    private var stableSince = 0L
    private var lastPackageSeen = false
    private var pollScheduled = false
    private var manualScrollPaused = false
    private var lastObservedScrollY: Int? = null
    private var lastObservedMaxScrollY: Int = 0
    private var lastScrollSourceKey: String? = null
    private var generationScrollInitialized = false
    private var lastAutoScrollAt = 0L
    private var scrollActionInFlight = false
    private var scrollGestureInFlight = false
    private var generationWasActive = false
    private var pendingText: String? = null
    private var pendingHandoff = false
    private var sendAttempts = 0
    private var lastSendAttemptAt = 0L
    private var sendConfirmationStartedAt = 0L
    private var sendGestureInFlight = false
    private var recoveryNeedsManualReview = false
    private var nonComposerBaselineHash: Int? = null
    private var quickReplyCandidateHash: Int? = null
    private var quickReplyStableSince = 0L
    private var newChatGestureInFlight = false
    private var newChatClickAttempts = 0
    private var lastNewChatClickAt = 0L

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollScheduled = false
            if (!AutoState.running) return
            try {
                evaluateCurrentScreen()
            } catch (e: Exception) {
                AutoState.logOncePerChange("页面检查发生异常，轮询将自动恢复：" + e.javaClass.simpleName)
            } finally {
                if (AutoState.running) {
                    schedulePoll(if (AutoState.phase == AutoState.Phase.GENERATING) GENERATING_POLL_MS else POLL_MS)
                } else {
                    scrollActionInFlight = false
                    scrollGestureInFlight = false
                }
            }
        }
    }

    private fun schedulePoll(delay: Long = 0L) {
        if (!AutoState.running || pollScheduled) return
        pollScheduled = true
        handler.postDelayed(pollRunnable, delay)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        enabled = true
        activeService = this
        AutoState.log("无障碍服务 onServiceConnected：服务实例已连接")
        PendingSendStore.initialize(applicationContext)
        PendingSendStore.load(applicationContext)?.let { saved ->
            pendingText = saved.text
            pendingHandoff = saved.handoff
            nonComposerBaselineHash = saved.baselineHash
            sendAttempts = saved.attempts
            recoveryNeedsManualReview = saved.attempts > 0
            if (AutoState.running) AutoState.phase = AutoState.Phase.WAITING_FOR_SEND
            AutoState.log(if (recoveryNeedsManualReview) "恢复时发现此前已尝试点击发送；为防止重复发送，必须由用户核对页面后明确选择恢复或确认已发送" else "已恢复尚未点击的待发送事务；只会在输入框与原文完全一致时重试")
        } ?: run {
            if (PendingSendStore.hasHandoffNavigation(applicationContext) && AutoState.running) {
                AutoState.phase = AutoState.Phase.WAITING_FOR_NEW_CHAT
                AutoState.log("已恢复新聊天交接阶段；等待新聊天输入框，不会误发普通续聊指令")
            }
        }
        handler.removeCallbacks(pollRunnable)
        pollScheduled = false
        schedulePoll()
    }

    private fun requestImmediatePollInternal() {
        if (!AutoState.running) return
        handler.removeCallbacks(pollRunnable)
        pollScheduled = false
        schedulePoll()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (activeService === this) activeService = null
        enabled = false
        AutoState.log("无障碍服务收到 onUnbind：系统正在解除绑定")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (activeService === this) activeService = null
        enabled = false
        chatGptVisible = false
        handler.removeCallbacks(pollRunnable)
        pollScheduled = false
        AutoState.log("无障碍服务收到 onDestroy：服务实例已销毁")
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!AutoState.running || event == null) return
        val pkg = event.packageName?.toString()
        if (pkg == CHATGPT_PACKAGE) chatGptVisible = true
        else if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null) {
            chatGptVisible = false
            VisualState.blueButtonCandidate = null
            VisualState.newChatButtonCandidate = null
            VisualState.latestText = ""
        }
        if (pkg == CHATGPT_PACKAGE) {
            if (!lastPackageSeen) AutoState.log("已检测到 ChatGPT 页面事件")
            lastPackageSeen = true
            if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) observeScrollEvent(event)
            // Schedule an immediate check only when none is already queued.
            schedulePoll()
        }
    }

    private fun evaluateCurrentScreen() {
        if (!AutoState.running) return
        val root = rootInActiveWindow ?: run {
            AutoState.logOncePerChange("暂时无法读取当前窗口")
            return
        }
        if (root.packageName?.toString() != CHATGPT_PACKAGE) return

        val accessibilityText = collectText(root)
        val visualFresh = VisualState.captureRunning &&
            System.currentTimeMillis() - VisualState.lastAnalysisAt in 0L..2500L
        val visualText = if (visualFresh) VisualState.latestText else ""
        val text = "$accessibilityText $visualText"
        val lower = text.lowercase()
        // Screen text changes alone are not proof of forward progress: cursor animation,
        // clocks and transient UI labels can change continuously. Only explicit state
        // transitions and confirmed send/response events reset the watchdog.
        val now = SystemClock.elapsedRealtime()
        AutoState.logOncePerChange("页面已读取，阶段：${AutoState.phase}")

        // Do not infer a context-limit event from arbitrary conversation history.
        // Require the actual popup message and its "新聊天" action in the same fresh
        // on-device OCR frame. This also prevents GENERATING text from triggering
        // navigation merely because an old message contains the same phrase.
        val visualLower = visualText.lowercase().replace(" ", "")
        val contextLimitPopup = visualFresh &&
            (visualLower.contains("上下文窗口已达上限") ||
                (visualLower.contains("contextwindow") &&
                    listOf("maximum", "exceeded", "too long", "limit").any { visualLower.contains(it) })) &&
            VisualState.newChatButtonCandidate != null
        if (contextLimitPopup) {
            handleContextLimit(root)
            return
        }

        val requestLimit = listOf(
            "too many requests", "rate limit", "you've reached your limit",
            "you have reached your limit", "usage limit reached", "请求过于频繁",
            "达到使用上限", "请稍后再试"
        ).any { lower.contains(it) }
        if (requestLimit) {
            AutoState.stop("检测到请求频率或使用额度限制提示，已暂停自动请求；等待限制解除后由用户手动恢复", applicationContext)
            applicationContext.stopService(android.content.Intent(applicationContext, ScreenCaptureService::class.java))
            applicationContext.stopService(android.content.Intent(applicationContext, AlarmAlertService::class.java))
            return
        }

        if (AutoState.researchMode && AutoState.phase !in listOf(
                AutoState.Phase.WAITING_FOR_SEND,
                AutoState.Phase.CONFIRMING_SEND,
                AutoState.Phase.WAITING_FOR_NEW_CHAT
            )) {
            AutoState.captureNextTaskFromVisibleText(text)
        }

        val generating = isGenerating(lower)
        val nonComposerHash = collectNonEditableText(root).hashCode()
        when (AutoState.phase) {
            AutoState.Phase.STOPPED -> return
            AutoState.Phase.WAITING_FOR_SEND -> {
                retryPendingSend(root)
            }
            AutoState.Phase.CONFIRMING_SEND -> {
                confirmPendingSend(root, lower)
            }
            AutoState.Phase.CHECKING_INITIAL -> {
                if (generating) {
                    AutoState.phase = AutoState.Phase.GENERATING
                    generationWasActive = true
                    generationScrollInitialized = false
                    AutoState.markProgress("检测到 ChatGPT 正在生成")
                    resetStability()
                    followWhileGenerating(root, now)
                } else sendContinueIfStable(root, text, now)
            }
            AutoState.Phase.WAITING_FOR_GENERATION, AutoState.Phase.WAITING_FOR_HANDOFF -> {
                if (generating) {
                    AutoState.phase = AutoState.Phase.GENERATING
                    generationWasActive = true
                    generationScrollInitialized = false
                    AutoState.markProgress("检测到新一轮回答开始")
                    resetStability()
                    followWhileGenerating(root, now)
                } else if (nonComposerBaselineHash != null && nonComposerHash != nonComposerBaselineHash && isComposerReady(lower)) {
                    if (quickReplyCandidateHash != nonComposerHash) {
                        quickReplyCandidateHash = nonComposerHash
                        quickReplyStableSince = now
                    } else if (quickReplyStableSince > 0L && now - quickReplyStableSince >= 3500L) {
                        nonComposerBaselineHash = null
                        quickReplyCandidateHash = null
                        quickReplyStableSince = 0L
                        AutoState.phase = AutoState.Phase.CHECKING_INITIAL
                        AutoState.markProgress("未捕获到生成中标识，但检测到非输入区内容变化并稳定；按快速完成回答处理")
                        resetStability()
                    }
                } else {
                    quickReplyCandidateHash = null
                    quickReplyStableSince = 0L
                }
            }
            AutoState.Phase.GENERATING -> {
                if (generating) {
                    generationWasActive = true
                    followWhileGenerating(root, now)
                    resetStability()
                } else {
                    if (generationWasActive) {
                        generationWasActive = false
                        generationScrollInitialized = false
                        scrollActionInFlight = false
                        scrollGestureInFlight = false
                        resetStability()
                        AutoState.log("检测到回答生成结束；已停止自动跟随，开始判断回答是否稳定完成")
                    }
                    sendContinueIfStable(root, text, now)
                }
            }
            AutoState.Phase.WAITING_FOR_NEW_CHAT -> {
                val popupStillVisible = visualLower.contains("上下文窗口已达上限") || visualLower.contains("contextwindow")
                val input = findInput(root)
                // An accessibility composer alone is not proof of navigation: the old chat
                // may still expose its composer behind a popup. Require a fresh OCR frame
                // in which the context-limit popup has disappeared.
                val baselineHash = PendingSendStore.newChatBaselineHash(applicationContext)
                val currentChatHash = collectChatFingerprint(root).hashCode()
                val chatContentChanged = baselineHash != null && currentChatHash != baselineHash
                if (visualFresh && !popupStillVisible && chatContentChanged && input != null && isComposerReady(lower)) {
                    PendingSendStore.resetNewChatClickAttempts(applicationContext)
                    newChatClickAttempts = 0
                    newChatGestureInFlight = false
                    nonComposerBaselineHash = collectNonEditableText(root).hashCode()
                    AutoState.log("已通过新鲜 OCR 确认上下文弹窗消失，且新聊天输入框可用；准备发送一次恢复指令")
                    beginSend(input, HANDOFF, true)
                }
            }
        }
    }

    private fun handleContextLimit(root: AccessibilityNodeInfo) {
        if (newChatGestureInFlight) return
        if (!PendingSendStore.ensureHandoffCycle(applicationContext)) {
            AutoState.stop("无法持久化上下文切换状态；为避免重复发送恢复指令，已暂停", applicationContext)
            return
        }
        if (PendingSendStore.isHandoffClaimed(applicationContext)) {
            AutoState.logOncePerChange("本次上下文切换的 HANDOFF 已提交或进入不确定状态；禁止再次发送")
            return
        }
        val now = SystemClock.elapsedRealtime()
        PendingSendStore.setNewChatBaselineHashIfAbsent(applicationContext, collectChatFingerprint(root).hashCode())
        newChatClickAttempts = PendingSendStore.newChatClickAttempts(applicationContext)
        if (!SendSafetyPolicy.mayAttemptNewChatClick(newChatClickAttempts, 2)) {
            AutoState.logOncePerChange("新聊天按钮已尝试点击2次但尚未确认页面切换；停止自动重试，等待用户处理")
            return
        }
        if (lastNewChatClickAt > 0L && now - lastNewChatClickAt < 1500L) return

        val labelNode = findNode(root) { node ->
            val label = buildString {
                append(node.text?.toString().orEmpty())
                append(' ')
                append(node.contentDescription?.toString().orEmpty())
            }.replace(" ", "").lowercase()
            (label.contains("新聊天") || label.contains("新对话") || label.contains("newchat")) &&
                node.isVisibleToUser
        }
        var clickable: AccessibilityNodeInfo? = labelNode
        var depth = 0
        while (clickable != null && depth < 6 && (!clickable.isClickable || !clickable.isEnabled)) {
            clickable = clickable.parent
            depth++
        }

        newChatClickAttempts = PendingSendStore.recordNewChatClick(applicationContext)
        PendingSendStore.setHandoffNavigation(applicationContext, true)
        AutoState.phase = AutoState.Phase.WAITING_FOR_NEW_CHAT
        lastNewChatClickAt = now
        if (clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
            markNewChatNavigation("无障碍节点点击新聊天按钮（父级深度 $depth）")
            return
        }

        // The popup's label is visible in OCR even when ChatGPT exposes no clickable
        // AccessibilityNodeInfo. Tap the center of the OCR text bounds from that same
        // fresh frame; never reuse a stale candidate or the send-button blue blob.
        val candidate = VisualState.newChatButtonCandidate
        val age = System.currentTimeMillis() - VisualState.lastAnalysisAt
        val width = VisualState.screenWidth
        val height = VisualState.screenHeight
        if (!VisualState.captureRunning || age !in 0L..1800L || candidate == null ||
            width <= 0 || height <= 0 || candidate.width() !in 8..500 || candidate.height() !in 8..180 ||
            candidate.left < 0 || candidate.top < 0 || candidate.right > width || candidate.bottom > height) {
            AutoState.logOncePerChange("已识别上下文上限提示，但新聊天文字坐标无效或已过期；本轮不执行盲点")
            return
        }
        val x = candidate.exactCenterX()
        val y = candidate.exactCenterY()
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 90L))
            .build()
        newChatGestureInFlight = true
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                newChatGestureInFlight = false
                markNewChatNavigation("视觉 OCR 定位到“新聊天”文字并点击（${x.toInt()},${y.toInt()}）")
                requestImmediatePollInternal()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                newChatGestureInFlight = false
                AutoState.log("新聊天按钮视觉点击被系统取消；保留本次点击记录，等待有限重试")
                requestImmediatePollInternal()
            }
        }, handler)
        if (!accepted) {
            newChatGestureInFlight = false
            AutoState.log("系统未接受新聊天点击手势；不会连续重复点击")
        }
    }

    private fun markNewChatNavigation(reason: String) {
        PendingSendStore.setHandoffNavigation(applicationContext, true)
        AutoState.phase = AutoState.Phase.WAITING_FOR_NEW_CHAT
        AutoState.markProgress("$reason；点击动作已执行，等待新聊天页面实际出现")
        resetStability()
        handler.postDelayed({ requestImmediatePollInternal() }, 700L)
    }

    private fun logNewChatDiagnostics(root: AccessibilityNodeInfo) {
        var logged = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (logged >= 24 || depth > 8) return
            if (node.isVisibleToUser) {
                val text = node.text?.toString().orEmpty().replace('\n', ' ').take(55)
                val desc = node.contentDescription?.toString().orEmpty().replace('\n', ' ').take(55)
                val id = node.viewIdResourceName ?: "无ID"
                val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                val topArea = bounds.top < (VisualState.screenHeight.coerceAtLeast(1) * 0.42f).toInt()
                if (topArea && (text.isNotBlank() || desc.isNotBlank() || node.isClickable)) {
                    AutoState.log("新聊天诊断[$logged] depth=$depth id=$id text=$text desc=$desc click=${node.isClickable} enabled=${node.isEnabled} bounds=$bounds")
                    logged++
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        if (logged == 0) AutoState.log("新聊天诊断：无障碍树顶部区域没有可见文本或可点击控件")
    }

    private fun sendContinueIfStable(root: AccessibilityNodeInfo, screenText: String, now: Long) {
        if (!isComposerReady(screenText.lowercase())) return
        val input = findInput(root) ?: run {
            AutoState.log("页面看似可输入，但未找到可编辑输入框")
            return
        }
        // Ignore OCR overlays and volatile UI timers; fingerprint conversation text only.
        val snapshot = StableTextPolicy.normalize(collectNonEditableText(root))
        if (snapshot.isBlank()) return
        if (snapshot != lastSnapshot) {
            lastSnapshot = snapshot
            stableSince = now
            return
        }
        if (stableSince == 0L || now - stableSince < STABLE_MS) return
        if (PendingSendStore.hasActiveHandoffCycle(applicationContext) &&
            PendingSendStore.isHandoffClaimed(applicationContext)) {
            PendingSendStore.completeHandoffCycle(applicationContext)
            AutoState.markProgress("新聊天中的恢复回答已稳定结束；本次上下文切换周期已关闭")
        }
        if (AutoState.researchMode && AutoState.researchPaused) {
            AutoState.logOncePerChange("暖剧研究已暂停；请在首页点击恢复研究后继续")
            return
        }
        val isResearchTask = AutoState.researchMode
        val outgoing = if (isResearchTask) AutoState.buildResearchInstruction() else CONTINUE_TEXT
        nonComposerBaselineHash = collectNonEditableText(root).hashCode()
        quickReplyCandidateHash = null
        quickReplyStableSince = 0L
        AutoState.log(if (AutoState.researchMode) "研究模式：根据已保存进度生成下一轮研究指令" else "页面稳定，准备输入“继续”")
        beginSend(input, outgoing, false, isResearchTask)
        resetStability()
    }

    private fun observeScrollEvent(event: AccessibilityEvent) {
        val source = event.source ?: return
        val currentY = event.getScrollY()
        val maxY = event.getMaxScrollY()
        if (!source.isScrollable && maxY <= 0) return

        // Scroll offsets belong to AccessibilityRecord (the event), not its source node.
        val sourceKey = (source.viewIdResourceName ?: "") + "|" + (source.className?.toString() ?: "")
        val now = SystemClock.elapsedRealtime()
        val previousY = if (sourceKey == lastScrollSourceKey) lastObservedScrollY else null
        if (previousY != null && ScrollFollowPolicy.isUserScrollingUp(previousY, currentY, lastAutoScrollAt, now)) {
            manualScrollPaused = true
            AutoState.logOncePerChange("检测到用户主动向上阅读；已暂停自动跟随，不会抢占屏幕")
        }
        if (ScrollFollowPolicy.isAtBottom(currentY, maxY, 96)) {
            if (manualScrollPaused) AutoState.log("检测到页面已回到底部；恢复自动跟随")
            manualScrollPaused = false
        }
        lastScrollSourceKey = sourceKey
        lastObservedScrollY = currentY
        lastObservedMaxScrollY = maxY
    }

    private fun followWhileGenerating(root: AccessibilityNodeInfo, now: Long) {
        if (scrollActionInFlight || scrollGestureInFlight) return
        val node = findBestScrollContainer(root) ?: return
        val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
        val sourceKey = (node.viewIdResourceName ?: "") + "|" + (node.className?.toString() ?: "")
        val hasScrollMetrics = sourceKey == lastScrollSourceKey &&
            lastObservedScrollY != null && lastObservedMaxScrollY > 0
        val currentY = if (hasScrollMetrics) lastObservedScrollY ?: 0 else 0
        val maxY = if (hasScrollMetrics) lastObservedMaxScrollY else 0
        val tolerance = maxOf(96, (bounds.height() * 0.08f).toInt())
        val atBottom = hasScrollMetrics &&
            ScrollFollowPolicy.isAtBottom(currentY, maxY, tolerance)

        if (!generationScrollInitialized) {
            generationScrollInitialized = true
            // Without matching event metrics, do not guess the user's reading position.
            if (!hasScrollMetrics || !atBottom) {
                manualScrollPaused = true
                AutoState.log("回答开始时无法确认页面位于底部；为避免抢占阅读，暂不自动跟随")
            }
        }
        if (atBottom) {
            if (manualScrollPaused) {
                manualScrollPaused = false
                AutoState.log("检测到页面已回到底部；恢复自动跟随")
            }
            return
        }
        if (manualScrollPaused || !hasScrollMetrics || now - lastAutoScrollAt < 450L) return

        lastAutoScrollAt = now
        if (node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            scrollActionInFlight = true
            handler.postDelayed({
                scrollActionInFlight = false
                requestImmediatePollInternal()
            }, 350L)
            return
        }

        // Gesture fallback is permitted only when event metrics prove we are not at the bottom.
        if (bounds.width() <= 0 || bounds.height() <= 0 || atBottom) return
        val x = bounds.centerX().toFloat()
        val fromY = (bounds.top + bounds.height() * 0.68f).toFloat()
        val toY = (bounds.top + bounds.height() * 0.32f).toFloat()
        val path = Path().apply { moveTo(x, fromY); lineTo(x, toY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 180L))
            .build()
        scrollGestureInFlight = true
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                scrollGestureInFlight = false
                requestImmediatePollInternal()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                scrollGestureInFlight = false
                AutoState.logOncePerChange("自动跟随滚动手势被系统取消；稍后重新检查")
                requestImmediatePollInternal()
            }
        }, handler)
        if (!accepted) scrollGestureInFlight = false
    }

    private fun findBestScrollContainer(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val rootBounds = android.graphics.Rect().also(root::getBoundsInScreen)
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0L
        fun visit(node: AccessibilityNodeInfo) {
            if (node.isVisibleToUser && node.isScrollable && !node.isEditable) {
                val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
                val area = bounds.width().toLong() * bounds.height().toLong()
                val overlapsContent = bounds.bottom > rootBounds.top + rootBounds.height() * 0.18f &&
                    bounds.top < rootBounds.bottom - rootBounds.height() * 0.12f
                if (overlapsContent && bounds.width() > rootBounds.width() * 0.45f &&
                    bounds.height() > rootBounds.height() * 0.18f && area > bestArea) {
                    best = node
                    bestArea = area
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        visit(root)
        return best
    }

    private fun isGenerating(text: String): Boolean =
        listOf("停止生成", "stop generating", "正在思考", "正在生成", "cancel response").any { text.contains(it) }

    private fun isComposerReady(text: String): Boolean =
        listOf("消息", "message", "向 chatgpt 发送消息", "ask anything").any { text.contains(it) }

    private fun resetStability() { lastSnapshot = null; stableSince = 0L }

    private fun beginSend(input: AccessibilityNodeInfo, value: String, isHandoff: Boolean, isResearchTask: Boolean = false) {
        val existing = PendingSendStore.load(applicationContext)
        if (existing != null) {
            AutoState.phase = AutoState.Phase.WAITING_FOR_SEND
            AutoState.log("已有未完成发送事务；拒绝覆盖，先核对原输入内容")
            return
        }
        if (isResearchTask && !AutoState.claimResearchTaskForSubmission(applicationContext, value)) {
            AutoState.phase = AutoState.Phase.CHECKING_INITIAL
            AutoState.pauseResearchForDuplicate("检测到当前暖剧研究任务已提交过，且尚未更新为新任务；为防止重复发送，研究模式已自动暂停")
            return
        }
        if (!PendingSendStore.save(applicationContext, value, isHandoff, nonComposerBaselineHash)) {
            if (isResearchTask) AutoState.releaseResearchClaimBeforeInput(applicationContext, value)
            AutoState.phase = if (isHandoff) AutoState.Phase.WAITING_FOR_NEW_CHAT else AutoState.Phase.CHECKING_INITIAL
            AutoState.log("待发送事务无法写入本机存储；为避免消息丢失或重复发送，已取消本次输入")
            return
        }
        if (isHandoff && !PendingSendStore.claimHandoffSend(applicationContext)) {
            PendingSendStore.clear(applicationContext)
            AutoState.phase = AutoState.Phase.WAITING_FOR_HANDOFF
            AutoState.log("本次上下文切换的 HANDOFF 一次性锁已占用；拒绝重复发送")
            return
        }
        if (isHandoff) PendingSendStore.setHandoffNavigation(applicationContext, false)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        if (!input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            PendingSendStore.clear(applicationContext)
            if (isHandoff) {
                PendingSendStore.releaseHandoffClaimBeforeInput(applicationContext)
                PendingSendStore.setHandoffNavigation(applicationContext, true)
            }
            if (isResearchTask) AutoState.releaseResearchClaimBeforeInput(applicationContext, value)
            AutoState.log("输入文字失败：ACTION_SET_TEXT 未成功")
            AutoState.phase = if (isHandoff) AutoState.Phase.WAITING_FOR_NEW_CHAT else AutoState.Phase.CHECKING_INITIAL
            return
        }
        pendingText = value
        pendingHandoff = isHandoff
        sendAttempts = 0
        PendingSendStore.updateAttempts(applicationContext, 0)
        lastSendAttemptAt = 0L
        sendConfirmationStartedAt = 0L
        sendGestureInFlight = false
        AutoState.phase = AutoState.Phase.WAITING_FOR_SEND
        AutoState.markProgress("文字已写入输入框，等待识别并点击发送按钮；不会重复写入")
        handler.postDelayed({
            if (AutoState.running) rootInActiveWindow?.let { retryPendingSend(it) }
        }, 500L)
    }

    private fun retryPendingSend(root: AccessibilityNodeInfo) {
        if (recoveryNeedsManualReview) {
            AutoState.logOncePerChange("待发送事务处于不确定状态；等待用户核对页面，禁止自动重试")
            return
        }
        val value = pendingText ?: run {
            AutoState.phase = AutoState.Phase.CHECKING_INITIAL
            return
        }
        if (root.packageName?.toString() != CHATGPT_PACKAGE) return
        val now = SystemClock.elapsedRealtime()
        if (sendGestureInFlight || (sendAttempts > 0 && now - lastSendAttemptAt < 1200L)) return
        val saved = PendingSendStore.load(applicationContext)
        if (saved != null && saved.attempts > 0 && (lastSendAttemptAt == 0L || now - lastSendAttemptAt > 60_000L)) {
            recoveryNeedsManualReview = true
            AutoState.logOncePerChange("发送尝试已超过60秒仍未确认；为避免重复提交，已转为人工核对")
            return
        }
        if (saved != null && System.currentTimeMillis() - saved.createdAt > 24L * 60L * 60L * 1000L) {
            AutoState.logOncePerChange("待发送事务已超过24小时；为避免误发过期内容，自动发送已锁定，请手动检查")
            return
        }
        if (sendAttempts >= 5) {
            AutoState.logOncePerChange("发送按钮识别连续失败；已保留输入内容和事务记录，请检查页面后手动处理")
            return
        }
        val input = findInput(root)
        val currentValue = input?.text?.toString().orEmpty()
        if (!SendSafetyPolicy.mayRetry(currentValue, value)) {
            AutoState.logOncePerChange("输入框内容与待发送原文不完全一致；为保护用户编辑内容，暂停自动点击")
            return
        }
        sendAttempts++
        PendingSendStore.updateAttempts(applicationContext, sendAttempts)
        lastSendAttemptAt = now

        val sendLabel = findNode(root) { node ->
            val label = ((node.text?.toString() ?: "") + " " +
                (node.contentDescription?.toString() ?: "") + " " +
                (node.viewIdResourceName ?: "")).lowercase()
            listOf("发送", "send", "submit", "arrow_upward", "arrow-up", "ic_send").any { label.contains(it) } &&
                node.isVisibleToUser && isInComposerCorner(node, root)
        }
        var clickable = sendLabel
        var depth = 0
        while (clickable != null && depth < 5 && (!clickable.isClickable || !clickable.isEnabled)) {
            clickable = clickable.parent
            depth++
        }
        val nodeClicked = clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        if (nodeClicked) {
            beginSendConfirmation("无障碍引擎已触发发送控件点击（父级深度 $depth）")
            return
        }

        if (sendAttempts == 1) logSendButtonDiagnostics(root)
        if (tryVisualSendClick(root, value)) {
            beginSendConfirmation("视觉引擎已提交发送按钮候选点击手势")
        } else {
            AutoState.log("发送按钮未识别或视觉候选未通过校验（尝试 $sendAttempts/5）；保留输入内容")
        }
    }


    private fun isInComposerCorner(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo): Boolean {
        val screen = android.graphics.Rect().also(root::getBoundsInScreen)
        val bounds = android.graphics.Rect().also(node::getBoundsInScreen)
        if (screen.width() <= 0 || screen.height() <= 0 || bounds.width() <= 0 || bounds.height() <= 0) return false
        return bounds.centerX() >= screen.left + screen.width() * 0.55f &&
            bounds.centerY() >= screen.top + screen.height() * 0.65f &&
            bounds.right <= screen.right && bounds.bottom <= screen.bottom
    }

    /**
     * Conservative visual fallback. A candidate is usable only when it came from a
     * recent frame, belongs to the current screen dimensions, sits in the composer
     * region, and the composer text still exactly equals the pending payload.
     */
    private fun tryVisualSendClick(root: AccessibilityNodeInfo, expectedText: String): Boolean {
        if (sendGestureInFlight) return false
        val input = findInput(root) ?: return false
        if (input.text?.toString() != expectedText) return false

        val candidate = VisualState.blueButtonCandidate ?: return false
        val age = System.currentTimeMillis() - VisualState.lastAnalysisAt
        if (!VisualState.captureRunning || age !in 0L..2500L) return false
        val width = VisualState.screenWidth
        val height = VisualState.screenHeight
        if (width <= 0 || height <= 0) return false
        if (candidate.left < width * 0.70f || candidate.top < height * 0.72f) return false
        if (candidate.right > width || candidate.bottom > height) return false

        val x = candidate.exactCenterX()
        val y = candidate.exactCenterY()
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()
        sendGestureInFlight = true
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                sendGestureInFlight = false
                requestImmediatePollInternal()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                sendGestureInFlight = false
                AutoState.log("视觉发送手势被系统取消；保留输入内容")
                requestImmediatePollInternal()
            }
        }, handler)
        if (!accepted) sendGestureInFlight = false
        return accepted
    }

    private fun allowRetryAfterUserReviewInternal() {
        val saved = PendingSendStore.load(applicationContext) ?: return
        recoveryNeedsManualReview = false
        sendAttempts = 0
        PendingSendStore.updateAttempts(applicationContext, 0)
        pendingText = saved.text
        pendingHandoff = saved.handoff
        nonComposerBaselineHash = saved.baselineHash
        AutoState.phase = AutoState.Phase.WAITING_FOR_SEND
        AutoState.log("用户已确认页面输入框仍是原文且尚未发送；允许重新核对并尝试发送")
        requestImmediatePollInternal()
    }

    private fun confirmPendingSentByUserInternal() {
        if (PendingSendStore.load(applicationContext) == null) return
        nonComposerBaselineHash = PendingSendStore.load(applicationContext)?.baselineHash
        PendingSendStore.clear(applicationContext)
        pendingText = null
        pendingHandoff = false
        recoveryNeedsManualReview = false
        sendAttempts = 0
        AutoState.phase = AutoState.Phase.WAITING_FOR_GENERATION
        AutoState.log("用户确认该消息已经发送；已清除待发送事务，不会再次发送")
        requestImmediatePollInternal()
    }

    private fun discardPendingNotSentByUserInternal() {
        if (PendingSendStore.load(applicationContext) == null) return
        PendingSendStore.clear(applicationContext)
        pendingText = null
        pendingHandoff = false
        recoveryNeedsManualReview = false
        sendAttempts = 0
        nonComposerBaselineHash = null
        AutoState.phase = AutoState.Phase.CHECKING_INITIAL
        AutoState.log("用户确认该消息未发送且页面没有待发送原文；已清除事务，恢复普通页面检查")
        requestImmediatePollInternal()
    }

    private fun beginSendConfirmation(message: String) {
        sendConfirmationStartedAt = SystemClock.elapsedRealtime()
        AutoState.phase = AutoState.Phase.CONFIRMING_SEND
        AutoState.log(message + "；等待确认消息确实发送")
        handler.postDelayed({ requestImmediatePollInternal() }, 900L)
    }

    private fun confirmPendingSend(root: AccessibilityNodeInfo, screenText: String) {
        val value = pendingText ?: run {
            AutoState.phase = AutoState.Phase.CHECKING_INITIAL
            return
        }
        val inputNode = findInput(root)
        val inputText = inputNode?.text?.toString()
        val generating = isGenerating(screenText)
        if (SendSafetyPolicy.confirmsSubmission(inputNode != null, inputText, generating)) {
            pendingText = null
            PendingSendStore.clear(applicationContext)
            sendAttempts = 0
            sendGestureInFlight = false
            AutoState.phase = if (pendingHandoff) AutoState.Phase.WAITING_FOR_HANDOFF else AutoState.Phase.WAITING_FOR_GENERATION
            pendingHandoff = false
            AutoState.markProgress("已观察到输入框清空或新一轮生成，确认消息已提交")
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - sendConfirmationStartedAt
        if (elapsed >= 7000L) {
            AutoState.phase = AutoState.Phase.WAITING_FOR_SEND
            sendGestureInFlight = false
            AutoState.log("发送后7秒输入内容仍未清空且未检测到生成；未确认发送，保留原文并准备有限重试")
            if (sendAttempts >= 5) AutoState.log("自动点击已达到重试上限，请手动检查发送状态")
        }
    }

    private fun logSendButtonDiagnostics(root: AccessibilityNodeInfo) {
        var logged = 0
        fun walk(node: AccessibilityNodeInfo) {
            if (logged >= 12) return
            if (node.isVisibleToUser && (node.isClickable || node.isFocusable || node.isEditable)) {
                val id = node.viewIdResourceName ?: "无ID"
                val desc = node.contentDescription?.toString()?.take(70) ?: ""
                val text = node.text?.toString()?.take(70) ?: ""
                AutoState.log("控件诊断[$logged] id=$id text=$text desc=$desc clickable=${node.isClickable} enabled=${node.isEnabled}")
                logged++
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(::walk)
        }
        walk(root)
        if (logged == 0) AutoState.log("控件诊断：当前窗口没有可见的可交互节点")
    }

    private fun findInput(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findInput(child)
            if (found != null) return found
        }
        return null
    }

    private fun findNode(node: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNode(child, predicate)
            if (found != null) return found
        }
        return null
    }

    private fun collectText(node: AccessibilityNodeInfo): String {
        val own = listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).joinToString(" ")
        val children = (0 until node.childCount).mapNotNull { node.getChild(it)?.let(::collectText) }
        return (listOf(own) + children).joinToString(" ")
    }

    /** Fingerprint of the underlying conversation, excluding the context popup labels and composer. */
    private fun collectChatFingerprint(node: AccessibilityNodeInfo): String {
        if (node.isEditable) return ""
        val own = listOfNotNull(node.text?.toString(), node.contentDescription?.toString())
            .filter { value ->
                val normalized = value.replace(" ", "").lowercase()
                !normalized.contains("上下文窗口已达上限") && !normalized.contains("新聊天") &&
                    !normalized.contains("新对话") && !normalized.contains("newchat")
            }.joinToString(" ")
        val children = (0 until node.childCount).mapNotNull { node.getChild(it)?.let(::collectChatFingerprint) }
        return (listOf(own) + children).joinToString(" ")
    }

    /** Excludes editable composer content so clearing the input alone is not mistaken for a reply. */
    private fun collectNonEditableText(node: AccessibilityNodeInfo): String {
        if (node.isEditable) return ""
        val own = listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).joinToString(" ")
        val children = (0 until node.childCount).mapNotNull { node.getChild(it)?.let(::collectNonEditableText) }
        return (listOf(own) + children).joinToString(" ")
    }

    override fun onInterrupt() {
        AutoState.log("收到 onInterrupt：无障碍服务被中断回调（不代表系统授权开关已关闭）")
        handler.removeCallbacks(pollRunnable)
        pollScheduled = false
        // Keep the user's run intent; if Android reconnects the service, onServiceConnected resumes polling.
    }
}
