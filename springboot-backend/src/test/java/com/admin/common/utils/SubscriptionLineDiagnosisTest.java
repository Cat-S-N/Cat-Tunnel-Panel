package com.admin.common.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SubscriptionLineDiagnosisTest {
    @Test
    void classifiesNormalAndEachBlockingCondition() {
        assertNull(classify(false, false, false, false, false, false, true, 2));
        assertEquals("account_expired", classify(true, false, false, false, false, false, true, 2));
        assertEquals("account_disabled", classify(false, true, false, false, false, false, true, 2));
        assertEquals("account_quota", classify(false, false, true, false, false, false, true, 2));
        assertEquals("line_expired", classify(false, false, false, true, false, false, true, 2));
        assertEquals("line_quota", classify(false, false, false, false, true, false, true, 2));
        assertEquals("line_stopped", classify(false, false, false, false, false, true, true, 2));
        assertEquals("no_active_assignment", classify(false, false, false, false, false, false, false, 0));
        assertEquals("no_output_protocol", classify(false, false, false, false, false, false, true, 0));
    }

    @Test
    void accountBlockTakesPrecedenceOverLineAndProtocolStatus() {
        assertEquals("account_quota", classify(false, false, true, true, true, true, false, 0));
    }

    private String classify(boolean accountExpired, boolean accountDisabled, boolean accountQuota,
                            boolean lineExpired, boolean lineQuota, boolean stopped,
                            boolean assignment, int protocolCount) {
        return SubscriptionLineDiagnosis.reason(accountExpired, accountDisabled, accountQuota,
                lineExpired, lineQuota, stopped, assignment, protocolCount);
    }
}
