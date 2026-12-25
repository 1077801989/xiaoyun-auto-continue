package com.xiaoyun.autocontinue

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.security.MessageDigest

/** Persistent app state, research progress and bounded diagnostic log. */
object AutoState {
    enum class Phase { STOPPED, CHECKING_INITIAL, WAITING_FOR_SEND, CONFIRMING_SEND, WAITING_FOR_GENERATION, GENERATING, WAITING_FOR_NEW_CHAT, WAITING_FOR_HANDOFF }

    private const val PREFS = "xiaoyun_state"
    private const val KEY_RUNNING = "running"
    private const val KEY_RESEARCH = "research_mode"
    private const val KEY_NEXT_TASK = "next_research_task"
    private const val KEY_LAST_PROGRESS = "last_progress_at"
    private const val KEY_LOGS = "logs"
    private const val KEY_RESEARCH_HISTORY = "research_history"
    private const val KEY_RESEARCH_PAUSED = "research_paused"
    private const val KEY_LAST_RESEARCH_STATUS = "last_research_status"
    private const val KEY_LAST_SUBMITTED_TASK = "last_submitted_research_task_sha256"
    private const val KEY_RESEARCH_TASK_IN_FLIGHT = "research_task_in_flight"
    private var prefs: SharedPreferences? = null

    @Volatile var running = false
    @Volatile var phase = Phase.STOPPED
    @Volatile var lastStatus = "已停止"
    @Volatile var researchMode = false
        private set
    @Volatile var researchPaused = false
        private set
    private val researchHistory = ArrayDeque<String>()
    private var lastResearchStatusFingerprint = 0
    private var lastSubmittedResearchTaskHash = ""
    private var researchTaskInFlight = false
    @Volatile var nextResearchTask = "先梳理暖剧现有需求、已完成工作和仍待验证的关键问题，形成研究清单。"
        private set
    @Volatile var lastProgressAt = System.currentTimeMillis()
        private set
    private val lock = Any()
    private val entries = ArrayDeque<String>()
    @Volatile private var lastRepeatedMessage: String? = null
    private val formatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun initialize(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val p = prefs!!
            running = p.getBoolean(KEY_RUNNING, false)
            researchMode = p.getBoolean(KEY_RESEARCH, false)
            researchPaused = p.getBoolean(KEY_RESEARCH_PAUSED, false)
            lastResearchStatusFingerprint = p.getInt(KEY_LAST_RESEARCH_STATUS, 0)
            lastSubmittedResearchTaskHash = p.getString(KEY_LAST_SUBMITTED_TASK, "") ?: ""
            researchTaskInFlight = p.getBoolean(KEY_RESEARCH_TASK_IN_FLIGHT, false)
            p.getString(KEY_RESEARCH_HISTORY, "")?.lineSequence()?.filter { it.isNotBlank() }?.forEach { researchHistory.addLast(it) }
            while (researchHistory.size > 50) researchHistory.removeFirst()
            nextResearchTask = p.getString(KEY_NEXT_TASK, nextResearchTask) ?: nextResearchTask
            // Migration safety: an older app version did not persist submitted task identity.
            // If research mode was already active, conservatively assume the current task may
            // have been sent before upgrading and require an explicit user resume to resend it.
            if (researchMode && !p.contains(KEY_LAST_SUBMITTED_TASK)) {
                lastSubmittedResearchTaskHash = researchTaskHash(nextResearchTask)
                researchTaskInFlight = false
                researchPaused = true
                p.edit().putString(KEY_LAST_SUBMITTED_TASK, lastSubmittedResearchTaskHash)
                    .putBoolean(KEY_RESEARCH_TASK_IN_FLIGHT, false)
                    .putBoolean(KEY_RESEARCH_PAUSED, true).commit()
            }
            lastProgressAt = p.getLong(KEY_LAST_PROGRESS, System.currentTimeMillis())
            p.getString(KEY_LOGS, "")?.lineSequence()?.filter { it.isNotBlank() }?.forEach { entries.addLast(it) }
            while (entries.size > 120) entries.removeFirst()
            PendingSendStore.initialize(context.applicationContext)
            if (running) {
                phase = when {
                    PendingSendStore.load(context.applicationContext) != null -> Phase.WAITING_FOR_SEND
                    PendingSendStore.hasHandoffNavigation(context.applicationContext) -> Phase.WAITING_FOR_NEW_CHAT
                    else -> Phase.CHECKING_INITIAL
                }
                lastStatus = if (phase == Phase.WAITING_FOR_SEND) "检测到未完成的发送事务；将核对输入框后再决定是否继续" else "应用重新启动；等待恢复自动化状态"
            }
        }
    }

    fun setResearchMode(enabled: Boolean) {
        researchMode = enabled
        researchPaused = false
        prefs?.edit()?.putBoolean(KEY_RESEARCH, enabled)?.putBoolean(KEY_RESEARCH_PAUSED, false)?.apply()
        log(if (enabled) "已切换到暖剧项目研究模式" else "已切换到普通续聊模式")
    }

    fun resumeResearch(context: Context) {
        PendingSendStore.initialize(context.applicationContext)
        if (PendingSendStore.load(context.applicationContext) != null) {
            log("存在未确认的发送事务；暂不解除研究任务去重锁，请先核对发送状态")
            return
        }
        synchronized(lock) {
            // This is an explicit user action: it authorizes one deliberate retry of the same task.
            lastSubmittedResearchTaskHash = ""
            researchTaskInFlight = false
            prefs?.edit()?.remove(KEY_LAST_SUBMITTED_TASK)?.putBoolean(KEY_RESEARCH_TASK_IN_FLIGHT, false)?.commit()
            researchPaused = false
            prefs?.edit()?.putBoolean(KEY_RESEARCH_PAUSED, false)?.commit()
        }
        log("用户明确确认恢复暖剧研究；已解除当前任务去重锁，允许重新提交一次")
    }

    private fun researchTaskHash(task: String): String = MessageDigest.getInstance("SHA-256")
        .digest(task.trim().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Persist the task identity before it is placed into the composer. */
    fun claimResearchTaskForSubmission(context: Context, task: String): Boolean = synchronized(lock) {
        val hash = researchTaskHash(task)
        if (!SendSafetyPolicy.maySubmitResearchTask(hash, lastSubmittedResearchTaskHash, researchTaskInFlight)) return@synchronized false
        val committed = prefs?.edit()?.putString(KEY_LAST_SUBMITTED_TASK, hash)
            ?.putBoolean(KEY_RESEARCH_TASK_IN_FLIGHT, true)?.commit() ?: false
        if (committed) {
            lastSubmittedResearchTaskHash = hash
            researchTaskInFlight = true
        }
        committed
    }

    fun releaseResearchClaimBeforeInput(context: Context, task: String) = synchronized(lock) {
        val hash = researchTaskHash(task)
        if (lastSubmittedResearchTaskHash == hash && researchTaskInFlight) {
            lastSubmittedResearchTaskHash = ""
            researchTaskInFlight = false
            prefs?.edit()?.remove(KEY_LAST_SUBMITTED_TASK)?.putBoolean(KEY_RESEARCH_TASK_IN_FLIGHT, false)?.commit()
        }
    }

    fun pauseResearchForDuplicate(reason: String) {
        researchPaused = true
        prefs?.edit()?.putBoolean(KEY_RESEARCH_PAUSED, true)?.commit()
        logOncePerChange(reason)
    }

    fun updateNextResearchTask(task: String) {
        val clean = task.trim().take(500)
        if (clean.isBlank()) return
        nextResearchTask = clean
        researchTaskInFlight = false
        prefs?.edit()?.putString(KEY_NEXT_TASK, clean)?.putBoolean(KEY_RESEARCH_TASK_IN_FLIGHT, false)?.apply()
        markProgress("已保存下一项研究任务")
    }


    fun captureNextTaskFromVisibleText(text: String) {
        val pauseToken = "[XIAOYUN_STATUS]PAUSE[/XIAOYUN_STATUS]"
        val doneToken = "[XIAOYUN_STATUS]DONE[/XIAOYUN_STATUS]"
        val pauseAt = text.lastIndexOf(pauseToken, ignoreCase = true)
        val doneAt = text.lastIndexOf(doneToken, ignoreCase = true)
        val statusAt = maxOf(pauseAt, doneAt)
        val start = "[XIAOYUN_NEXT_TASK]"
        val taskAt = text.lastIndexOf(start, ignoreCase = true)
        if (statusAt >= 0 && statusAt >= taskAt) {
            val token = if (doneAt > pauseAt) doneToken else pauseToken
            val fingerprint = text.substring((statusAt - 500).coerceAtLeast(0), (statusAt + token.length).coerceAtMost(text.length)).hashCode()
            if (fingerprint != lastResearchStatusFingerprint) {
                lastResearchStatusFingerprint = fingerprint
                prefs?.edit()?.putInt(KEY_LAST_RESEARCH_STATUS, fingerprint)?.apply()
                researchPaused = true
                prefs?.edit()?.putBoolean(KEY_RESEARCH_PAUSED, true)?.apply()
                logOncePerChange(if (token == doneToken) "研究任务标记为完成；已暂停自动研究，等待用户决定" else "研究任务请求暂停；已等待用户确认")
            }
            return
        }
        val end = "[/XIAOYUN_NEXT_TASK]"
        val from = text.lastIndexOf(start, ignoreCase = true)
        if (from < 0) return
        val contentStart = from + start.length
        val to = text.indexOf(end, contentStart, ignoreCase = true)
        if (to <= contentStart) return
        val candidate = text.substring(contentStart, to).replace(Regex("\\s+"), " ").trim()
        if (candidate.isNotBlank() && candidate != nextResearchTask) {
            if (researchHistory.contains(candidate)) {
                logOncePerChange("研究模式检测到重复任务，未覆盖当前任务")
                return
            }
            if (nextResearchTask.isNotBlank()) researchHistory.addLast(nextResearchTask)
            while (researchHistory.size > 50) researchHistory.removeFirst()
            prefs?.edit()?.putString(KEY_RESEARCH_HISTORY, researchHistory.joinToString("\n"))?.apply()
            updateNextResearchTask(candidate)
        }
    }

    fun buildResearchInstruction(): String = """你正在协助推进长期项目“暖剧”。请先结合当前对话和此前已保存的研究成果，执行这一项明确任务：
$nextResearchTask

要求：先核对已有结论，不重复已经完成的研究；区分已验证事实、推测和待核实事项；优先使用合法、可持续、适合中国大陆使用的方案；考虑奶奶端低性能设备、低功耗、低内存、低流量，以及家人端授权和隐私安全。完成本轮任务后，简要总结新增成果、证据与尚存风险，并根据本轮成果自主决定下一项最有价值的具体研究任务。
若研究已完成或必须等待用户决定，请在回答末尾附上 [XIAOYUN_STATUS]DONE[/XIAOYUN_STATUS] 或 [XIAOYUN_STATUS]PAUSE[/XIAOYUN_STATUS]；否则附上下一任务标记：
[XIAOYUN_NEXT_TASK]下一项具体、可执行的研究任务[/XIAOYUN_NEXT_TASK]
不得重复近50项已记录任务；若没有可靠的新任务，请暂停，不要编造资料。""".trimIndent()

    fun touchProgress() {
        lastProgressAt = System.currentTimeMillis()
        prefs?.edit()?.putLong(KEY_LAST_PROGRESS, lastProgressAt)?.apply()
        Watchdog.scheduleIfRunning()
    }

    fun markProgress(message: String) {
        lastProgressAt = System.currentTimeMillis()
        prefs?.edit()?.putLong(KEY_LAST_PROGRESS, lastProgressAt)?.apply()
        log(message)
        Watchdog.scheduleIfRunning()
    }

    fun log(message: String) {
        val line = "${formatter.format(Date())}  $message"
        synchronized(lock) {
            entries.addFirst(line)
            while (entries.size > 120) entries.removeLast()
            prefs?.edit()?.putString(KEY_LOGS, entries.joinToString("\n"))?.apply()
        }
        lastStatus = message
        android.util.Log.i("XiaoYun", message)
    }

    fun logText(): String = synchronized(lock) { entries.joinToString("\n") }

    fun logOncePerChange(message: String) {
        if (lastRepeatedMessage != message) {
            lastRepeatedMessage = message
            log(message)
        }
    }

    fun start(context: Context? = null) {
        val appContext = context ?: throw IllegalStateException("启动自动化必须提供 Context")
        PendingSendStore.initialize(appContext)
        running = true
        phase = when {
            PendingSendStore.load(appContext) != null -> Phase.WAITING_FOR_SEND
            PendingSendStore.hasHandoffNavigation(appContext) -> Phase.WAITING_FOR_NEW_CHAT
            else -> Phase.CHECKING_INITIAL
        }
        lastProgressAt = System.currentTimeMillis()
        prefs?.edit()?.putBoolean(KEY_RUNNING, true)?.putLong(KEY_LAST_PROGRESS, lastProgressAt)?.apply()
        log(if (phase == Phase.WAITING_FOR_SEND) "自动续聊已启动：发现上次未完成发送事务，将先核对输入框" else "自动续聊已启动，等待识别 ChatGPT 页面")
        context?.let { Watchdog.schedule(it) }
    }

    fun suspendAfterReboot(context: Context) {
        initialize(context)
        running = false
        phase = Phase.STOPPED
        prefs?.edit()?.putBoolean(KEY_RUNNING, false)?.apply()
        Watchdog.cancel(context)
        log("设备重启后已暂停自动续聊；待发送事务保留，需用户检查页面并手动重新启动")
    }

    fun stop(reason: String = "已停止", context: Context? = null) {
        running = false
        phase = Phase.STOPPED
        prefs?.edit()?.putBoolean(KEY_RUNNING, false)?.apply()
        context?.let { Watchdog.cancel(it) }
        log(reason)
    }
}
