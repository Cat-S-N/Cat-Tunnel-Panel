package com.admin.common.utils;

/** Pure status classification shared by subscription line diagnostics. */
public final class SubscriptionLineDiagnosis {
    private SubscriptionLineDiagnosis() { }

    public static String reason(boolean accountExpired, boolean accountDisabled, boolean accountQuotaExceeded,
                                boolean lineExpired, boolean lineQuotaExceeded, boolean lineStopped,
                                boolean activeAssignment, int aggregateProtocolCount) {
        if (accountExpired) return "account_expired";
        if (accountDisabled) return "account_disabled";
        if (accountQuotaExceeded) return "account_quota";
        if (lineExpired) return "line_expired";
        if (lineQuotaExceeded) return "line_quota";
        if (lineStopped) return "line_stopped";
        if (!activeAssignment) return "no_active_assignment";
        if (aggregateProtocolCount <= 0) return "no_output_protocol";
        return null;
    }
}
