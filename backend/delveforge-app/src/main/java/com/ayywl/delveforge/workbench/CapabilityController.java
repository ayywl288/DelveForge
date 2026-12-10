package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.RunCapabilities.Skill;
import com.ayywl.delveforge.application.workbench.RunCapabilities.SkillCatalog;
import com.ayywl.delveforge.application.workbench.Workbench;
import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpClientManager;
import com.ayywl.delveforge.infrastructure.workbench.WorkbenchSkills;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/workbench")
public final class CapabilityController {
    public record Instructions(String text) {}

    private final Workbench store;
    private final WorkbenchSkills skills;
    private final McpClientManager mcp;

    public CapabilityController(Workbench store, WorkbenchSkills skills, McpClientManager mcp) {
        this.store = store;
        this.skills = skills;
        this.mcp = mcp;
    }

    @GetMapping("/conversations/{id}/skills")
    public List<Skill> catalog(@PathVariable String id) {
        return store.skillCatalog(id);
    }

    @GetMapping("/conversations/{id}/skills/status")
    public SkillCatalog skillStatus(@PathVariable String id) {
        return store.skillStatus(id);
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
    public McpClientManager.Status mcp() {
        return mcp.status();
    }

    @ExceptionHandler(WorkbenchRejection.class)
    public ResponseEntity<Map<String, String>> invalid(WorkbenchRejection failure) {
        return WorkbenchController.rejectionResponse(failure);
    }
}
