package com.xiaoyun.autocontinue

/** Pure decision rules for protecting user-edited composer text and send confirmation. */
internal object SendSafetyPolicy {
    fun mayRetry(currentComposerText: String?, pendingText: String): Boolean =
        currentComposerText != null && currentComposerText == pendingText

    fun confirmsSubmission(inputNodeAvailable: Boolean, inputText: String?, generating: Boolean): Boolean =
        generating || (inputNodeAvailable && inputText.isNullOrBlank())

    fun maySubmitResearchTask(taskHash: String, lastSubmittedHash: String, inFlight: Boolean): Boolean =
        taskHash.isNotBlank() && taskHash != lastSubmittedHash && !inFlight

    fun mayClaimHandoff(activeCycle: Boolean, alreadyClaimed: Boolean): Boolean =
        activeCycle && !alreadyClaimed

    fun mayAttemptNewChatClick(previousAttempts: Int, maximumAttempts: Int = 2): Boolean =
        previousAttempts in 0 until maximumAttempts
}
