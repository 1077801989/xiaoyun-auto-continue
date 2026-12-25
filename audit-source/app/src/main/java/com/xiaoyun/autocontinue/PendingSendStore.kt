package com.xiaoyun.autocontinue

import android.content.Context
import android.content.SharedPreferences

/** Durable send transaction. Ambiguous transactions are never overwritten or blindly resent. */
internal object PendingSendStore {
    data class Pending(val text: String, val handoff: Boolean, val attempts: Int, val createdAt: Long, val baselineHash: Int?)
    private const val PREFS = "xiaoyun_pending_send"
    private const val TEXT = "text"
    private const val HANDOFF = "handoff"
    private const val ATTEMPTS = "attempts"
    private const val CREATED = "created"
    private const val ACTIVE = "active"
    private const val HANDOFF_NAVIGATION = "handoff_navigation"
    private const val BASELINE_HASH = "baseline_hash"
    private const val HANDOFF_CYCLE_ACTIVE = "handoff_cycle_active"
    private const val HANDOFF_CLAIMED = "handoff_claimed"
    private const val NEW_CHAT_ATTEMPTS = "new_chat_attempts"
    private const val NEW_CHAT_BASELINE_HASH = "new_chat_baseline_hash"
    @Volatile private var prefs: SharedPreferences? = null

    fun initialize(context: Context) { if (prefs == null) synchronized(this) { if (prefs == null) prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE) } }
    fun save(context: Context, text: String, handoff: Boolean, baselineHash: Int?): Boolean {
        initialize(context)
        require(text.isNotBlank())
        val editor = prefs!!.edit().putString(TEXT, text).putBoolean(HANDOFF, handoff).putInt(ATTEMPTS, 0)
            .putLong(CREATED, System.currentTimeMillis()).putBoolean(ACTIVE, true)
        if (baselineHash != null) editor.putInt(BASELINE_HASH, baselineHash) else editor.remove(BASELINE_HASH)
        return editor.commit()
    }
    fun load(context: Context): Pending? {
        initialize(context)
        val p = prefs!!
        if (!p.getBoolean(ACTIVE, false)) return null
        val text = p.getString(TEXT, null)?.takeIf { it.isNotBlank() } ?: return null
        return Pending(text, p.getBoolean(HANDOFF, false), p.getInt(ATTEMPTS, 0), p.getLong(CREATED, 0L),
            if (p.contains(BASELINE_HASH)) p.getInt(BASELINE_HASH, 0) else null)
    }
    fun updateAttempts(context: Context, attempts: Int) { initialize(context); prefs!!.edit().putInt(ATTEMPTS, attempts.coerceAtLeast(0)).commit() }
    fun setHandoffNavigation(context: Context, pending: Boolean) { initialize(context); prefs!!.edit().putBoolean(HANDOFF_NAVIGATION, pending).commit() }
    fun hasHandoffNavigation(context: Context): Boolean { initialize(context); return prefs!!.getBoolean(HANDOFF_NAVIGATION, false) }

    /** Start one durable context-switch cycle; an existing cycle is never replaced. */
    @Synchronized fun ensureHandoffCycle(context: Context): Boolean {
        initialize(context)
        val p = prefs!!
        if (p.getBoolean(HANDOFF_CYCLE_ACTIVE, false)) return true
        return p.edit().putBoolean(HANDOFF_CYCLE_ACTIVE, true)
            .putBoolean(HANDOFF_CLAIMED, false).putInt(NEW_CHAT_ATTEMPTS, 0).remove(NEW_CHAT_BASELINE_HASH).commit()
    }

    fun hasActiveHandoffCycle(context: Context): Boolean {
        initialize(context); return prefs!!.getBoolean(HANDOFF_CYCLE_ACTIVE, false)
    }

    /** The HANDOFF payload can be claimed only once within the active context-switch cycle. */
    @Synchronized fun claimHandoffSend(context: Context): Boolean {
        initialize(context)
        val p = prefs!!
        if (!SendSafetyPolicy.mayClaimHandoff(p.getBoolean(HANDOFF_CYCLE_ACTIVE, false), p.getBoolean(HANDOFF_CLAIMED, false))) return false
        return p.edit().putBoolean(HANDOFF_CLAIMED, true).commit()
    }

    fun isHandoffClaimed(context: Context): Boolean {
        initialize(context); return prefs!!.getBoolean(HANDOFF_CLAIMED, false)
    }

    fun releaseHandoffClaimBeforeInput(context: Context) {
        initialize(context); prefs!!.edit().putBoolean(HANDOFF_CLAIMED, false).commit()
    }

    @Synchronized fun recordNewChatClick(context: Context): Int {
        initialize(context)
        val next = prefs!!.getInt(NEW_CHAT_ATTEMPTS, 0) + 1
        prefs!!.edit().putInt(NEW_CHAT_ATTEMPTS, next).commit()
        return next
    }

    fun newChatClickAttempts(context: Context): Int {
        initialize(context); return prefs!!.getInt(NEW_CHAT_ATTEMPTS, 0)
    }

    fun resetNewChatClickAttempts(context: Context) {
        initialize(context); prefs!!.edit().putInt(NEW_CHAT_ATTEMPTS, 0).commit()
    }

    fun setNewChatBaselineHashIfAbsent(context: Context, hash: Int) {
        initialize(context)
        if (!prefs!!.contains(NEW_CHAT_BASELINE_HASH)) prefs!!.edit().putInt(NEW_CHAT_BASELINE_HASH, hash).commit()
    }

    fun newChatBaselineHash(context: Context): Int? {
        initialize(context)
        return if (prefs!!.contains(NEW_CHAT_BASELINE_HASH)) prefs!!.getInt(NEW_CHAT_BASELINE_HASH, 0) else null
    }

    /** Called only after a response in the new chat has completed. */
    fun completeHandoffCycle(context: Context) {
        initialize(context)
        prefs!!.edit().putBoolean(HANDOFF_CYCLE_ACTIVE, false)
            .putBoolean(HANDOFF_CLAIMED, false).putBoolean(HANDOFF_NAVIGATION, false)
            .putInt(NEW_CHAT_ATTEMPTS, 0).remove(NEW_CHAT_BASELINE_HASH).commit()
    }

    /** Clear only a send transaction; keep context-switch safety locks intact. */
    fun clear(context: Context) {
        initialize(context)
        prefs!!.edit().remove(TEXT).remove(HANDOFF).remove(ATTEMPTS).remove(CREATED)
            .remove(ACTIVE).remove(BASELINE_HASH).commit()
    }
}
