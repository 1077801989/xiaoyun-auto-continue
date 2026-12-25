package com.xiaoyun.autocontinue

import android.graphics.Rect

/** Latest on-device visual analysis. Screen contents are never uploaded. */
object VisualState {
    @Volatile var captureRunning: Boolean = false
    @Volatile var latestText: String = ""
    @Volatile var blueButtonCandidate: Rect? = null
    /** OCR bounds of the visible ChatGPT "新聊天" action; valid only for the latest frame. */
    @Volatile var newChatButtonCandidate: Rect? = null
    @Volatile var screenWidth: Int = 0
    @Volatile var screenHeight: Int = 0
    @Volatile var lastAnalysisAt: Long = 0L

    fun update(text: String, candidate: Rect?, newChatCandidate: Rect?, width: Int, height: Int) {
        latestText = text
        blueButtonCandidate = candidate
        newChatButtonCandidate = newChatCandidate
        screenWidth = width
        screenHeight = height
        lastAnalysisAt = System.currentTimeMillis()
    }
}
