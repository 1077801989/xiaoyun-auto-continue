package com.xiaoyun.autocontinue

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SendSafetyPolicyTest {
    @Test fun retryRequiresExactComposerMatch() {
        assertTrue(SendSafetyPolicy.mayRetry("继续", "继续"))
        assertFalse(SendSafetyPolicy.mayRetry("继续还有问题", "继续"))
        assertFalse(SendSafetyPolicy.mayRetry("已编辑", "继续"))
        assertFalse(SendSafetyPolicy.mayRetry(null, "继续"))
    }

    @Test fun researchTaskCannotBeSubmittedTwiceUntilTaskChanges() {
        assertTrue(SendSafetyPolicy.maySubmitResearchTask("task-b", "task-a", false))
        assertFalse(SendSafetyPolicy.maySubmitResearchTask("task-a", "task-a", false))
        assertFalse(SendSafetyPolicy.maySubmitResearchTask("task-b", "task-a", true))
        assertFalse(SendSafetyPolicy.maySubmitResearchTask("", "task-a", false))
    }

    @Test fun handoffCanOnlyBeClaimedOncePerActiveCycle() {
        assertTrue(SendSafetyPolicy.mayClaimHandoff(true, false))
        assertFalse(SendSafetyPolicy.mayClaimHandoff(true, true))
        assertFalse(SendSafetyPolicy.mayClaimHandoff(false, false))
    }

    @Test fun newChatClickAttemptsAreBounded() {
        assertTrue(SendSafetyPolicy.mayAttemptNewChatClick(0, 2))
        assertTrue(SendSafetyPolicy.mayAttemptNewChatClick(1, 2))
        assertFalse(SendSafetyPolicy.mayAttemptNewChatClick(2, 2))
    }

    @Test fun composerMismatchDoesNotConfirmSubmission() {
        assertFalse(SendSafetyPolicy.confirmsSubmission(true, "用户修改的内容", false))
        assertFalse(SendSafetyPolicy.confirmsSubmission(true, "继续", false))
        assertFalse(SendSafetyPolicy.confirmsSubmission(false, null, false))
        assertTrue(SendSafetyPolicy.confirmsSubmission(true, "", false))
        assertTrue(SendSafetyPolicy.confirmsSubmission(true, "继续", true))
    }
}
