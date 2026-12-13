package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.ConversationAgent;
import com.ayywl.delveforge.application.workbench.ExternalAction;
import com.ayywl.delveforge.application.workbench.RunCapabilities.Skill;
import com.ayywl.delveforge.application.workbench.RunCapabilities.SkillCatalog;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpClientManager;
import com.ayywl.delveforge.infrastructure.workbench.WorkbenchSkills;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/workbench")
public final class CapabilityController {
    public record Instructions(String text) {}
    public record ExternalApprovals(ExternalAction.Approval approval, List<ExternalAction.Approval> unresolved,
            boolean sessionAllowed, List<ExternalAction.SessionAccess> sessions) {}
    public record Decision(Boolean approve, Boolean forSession) {}

    static final String SESSION_HEADER = "X-Workbench-Session";
    public record ResolutionRequest(ExternalAction.Outcome outcome) {}

    private final Workbench store;
    private final WorkbenchSkills skills;
    private final McpClientManager mcp;
    private final ConversationAgent agent;

    public CapabilityController(Workbench store, WorkbenchSkills skills, McpClientManager mcp, ConversationAgent agent) {
        this.store = store;
        this.skills = skills;
        this.mcp = mcp;
        this.agent = agent;
    }

    @GetMapping("/conversations/{id}/skills")
    public List<Skill> catalog(@PathVariable String id) {
        return store.skillCatalog(id);
    }

    @GetMapping("/conversations/{id}/skills/status")
    public SkillCatalog skillStatus(@PathVariable String id) {
        return store.skillStatus(id);
    }

    @GetMapping("/skills/directory")
    public Map<String, String> userDirectory() {
        return Map.of("path", skills.directory(null, null, false));
    }

    @PostMapping("/skills/directory/open")
    public void openUserDirectory() {
        skills.directory(null, null, true);
    }

    @PostMapping("/projects/{id}/skills/directory/open")
    public void openProjectDirectory(@PathVariable String id) {
        String path = store.projects().stream()
                .filter(row -> id.equals(row.get("id")) && "READY".equals(row.get("state")))
                .map(row -> (String) row.get("workcopy"))
                .findFirst().orElseThrow(() -> new WorkbenchRejection(WorkbenchRejection.Kind.MISSING,
                        "请先选择已就绪的项目"));
        skills.directory(id, path, true);
    }

    @GetMapping("/instructions")
    public Instructions instructions() {
        return new Instructions(skills.userInstructions());
    }

    @PostMapping("/instructions")
    public void save(@RequestBody Instructions value) {
        skills.saveUserInstructions(value.text());
    }

    @GetMapping("/github-issues")
    public McpClientManager.GithubStatus githubIssues() {
        return mcp.githubStatus();
    }

    @GetMapping("/mcp")
    public McpClientManager.Status mcp(HttpServletRequest request) {
        return mcp.status(request.getLocalPort());
    }

    @GetMapping("/conversations/{id}/external-approval")
    public ExternalApprovals externalApprovals(@PathVariable String id,
            @RequestHeader(name = SESSION_HEADER, required = false) String browserSession) {
        ExternalAction.Approval approval = store.pendingApproval(id).orElse(null);
        return new ExternalApprovals(approval, store.unresolvedApprovals(id),
                store.canApproveForSession(id, approval, browserSession), store.sessionApprovals(id, browserSession));
    }

    @PostMapping("/conversations/{id}/mcp-session/{server}/revoke")
    public void revokeSession(@PathVariable String id, @PathVariable String server,
            @RequestHeader(SESSION_HEADER) String browserSession) {
        store.revokeSessionApproval(id, browserSession, server);
    }

    @PostMapping("/mcp/session/end")
    public void endSession(@RequestHeader(SESSION_HEADER) String browserSession) {
        store.endApprovalSession(browserSession);
    }

    @PostMapping("/conversations/{id}/external-approval/{invocation}")
    public Map<String, String> decide(@PathVariable String id, @PathVariable String invocation,
            @RequestBody Decision decision,
            @RequestHeader(name = SESSION_HEADER, required = false) String browserSession) {
        if (decision.approve() == null || Boolean.TRUE.equals(decision.forSession()) && !decision.approve()) {
            throw new WorkbenchRejection(WorkbenchRejection.Kind.INVALID, "请选择批准或拒绝");
        }
        ExternalAction.State result = Boolean.TRUE.equals(decision.forSession())
                ? agent.approveForSession(id, invocation, browserSession)
                : agent.decideApproval(id, invocation, decision.approve());
        return Map.of("state", result.name());
    }

    @PostMapping("/conversations/{id}/external-approval/{invocation}/resolution")
    public ExternalAction.Resolution resolve(@PathVariable String id, @PathVariable String invocation,
            @RequestBody ResolutionRequest request) {
        return store.resolveUnknownApproval(id, invocation, request.outcome());
    }

    @ExceptionHandler(WorkbenchRejection.class)
    public ResponseEntity<Map<String, String>> invalid(WorkbenchRejection failure) {
        return WorkbenchController.rejectionResponse(failure);
    }
}
