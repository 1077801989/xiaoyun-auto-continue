package com.xiaoyun.autocontinue

/** Normalizes volatile presentation text before deciding that a response is complete. */
internal object StableTextPolicy {
    fun normalize(text: String): String = text
        .replace(Regex("(?i)(思考了|已思考|thought\\s+for)\\s*\\d+\\s*(秒|分钟|分|s|sec|seconds|m|min|minutes)"), " ")
        .replace(Regex("(?i)\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b"), " ")
        .replace(Regex("(?i)\\b\\d+(?:\\.\\d+)?\\s*(?:tokens?/s|t/s)\\b"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

/** Deterministic rules for distinguishing user scrolls from automatic following. */
internal object ScrollFollowPolicy {
    fun isUserScrollingUp(previousY: Int, currentY: Int, lastAutoScrollAt: Long, now: Long): Boolean =
        currentY < previousY - 8 && now - lastAutoScrollAt > 1100L

    fun isAtBottom(currentY: Int, maxY: Int, tolerance: Int): Boolean =
        maxY > 0 && currentY >= maxY - tolerance.coerceAtLeast(0)
}
