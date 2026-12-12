package com.ayywl.delveforge.application.workbench;

import java.util.List;

/** 仅由宿主连接和已冻结的调用派生。审批确认确切参数与远端审阅版本。 */
public record ExternalAction(String server, String tool, String revision, String arguments, String target,
        Review review) {
    public record Review(String head, String baseline, String diffSha256, String checksSha256, List<String> checks) {
        public Review {
            checks = List.copyOf(checks);
        }
    }

    public record Approval(String callId, String runId, ExternalAction action, State state) {}

    public record SessionAccess(String server, int toolCount, String expiresAt) {}

    /** 用户独立核对远端后记录的事实，原审批和回执仍保留 UNKNOWN。 */
    public record Resolution(Outcome outcome, String resolvedAt) {}

    public enum Outcome {
        EXECUTED, NOT_EXECUTED
    }

    public enum State {
        PENDING, APPROVED, REJECTED, STALE, EXECUTING, SUCCEEDED, UNKNOWN
    }
}
