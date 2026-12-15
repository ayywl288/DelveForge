package com.ayywl.delveforge.infrastructure.workbench;

import com.ayywl.delveforge.application.agent.AgentContextBudget;
import com.ayywl.delveforge.application.agent.AgentModelPort;
import com.ayywl.delveforge.application.agent.AgentProtocol;
import com.ayywl.delveforge.application.workbench.WorkbenchModels;
import com.ayywl.delveforge.workbench.WorkbenchApplication;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 浏览器联合验收入口。保留实际控制器、调度、持久化和 MCP 传输，替换模型和远端服务地址。 */
@TestConfiguration(proxyBeanMethods = false)
public class BrowserIntegrationFixture {
    public static void main(String[] args) throws IOException {
        var context = SpringApplication.run(new Class<?>[]{WorkbenchApplication.class, BrowserIntegrationFixture.class}, args);
        // 仅供夹具父进程通过专用 stdin 请求正常关闭，复用 Spring 的实际生命周期。
        if (System.in.read() == 'Q') {
            context.close();
        }
    }

    @Bean
    @Primary
    McpClientManager fixtureGithub(@Value("${fixture.port}") int port, Path root, ObjectMapper json,
            DataSource database) {
        return new McpClientManager(root, true, URI.create("http://127.0.0.1:" + port + "/fixture/mcp"),
                name -> "DELVEFORGE_CREDENTIAL_MASTER_KEY".equals(name)
                        ? "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=" : "synthetic-browser-fixture",
                json, Duration.ofSeconds(15), database, Clock.systemUTC());
    }

    @Bean
    @Primary
    WorkbenchModels fixtureModels(ObjectMapper json) {
        var models = mock(WorkbenchModels.class);
        var choice = new WorkbenchModels.Choice("fixture", "local", "off");
        var frozen = new WorkbenchModels.Frozen(choice, "fixture", "", "", "",
                new AgentContextBudget(32000, 2048, .9), "fixture");
        var identity = new AgentModelPort.Identity("fixture", "loopback", "local", "off");
        var view = new WorkbenchModels.View(identity, 32000, 2048);
        AgentModelPort model = (history, fixedTools) -> {
            var available = new ArrayList<AgentProtocol.ToolSpec>();
            for (var message : history) {
                if (message.text().startsWith("本任务 MCP 服务")) {
                    try {
                        for (var item : json.readTree(message.text().split("当前定义：", 2)[1])) {
                            available.add(new AgentProtocol.ToolSpec(item.path("id").asText(),
                                    item.path("description").asText(), item.path("schema").toString()));
                        }
                    } catch (java.io.IOException invalid) {
                        throw new AssertionError(invalid);
                    }
                }
            }
            var tools = available;
            var last = history.getLast();
            if ("user".equals(last.role())) {
                if (last.text().contains("fixture-multi!")) {
                    String search = tools.stream().map(AgentProtocol.ToolSpec::name)
                            .filter(name -> name.startsWith("mcp_fixture_second_search_docs_")).findFirst().orElseThrow();
                    return new AgentProtocol.Reply("", List.of(
                            mcpCall("issues", "mcp_github_issues_issue_read",
                                    "{\"method\":\"get\",\"owner\":\"fixture\",\"repo\":\"test\",\"issue_number\":6}"),
                            mcpCall("docs", search, "{\"query\":\"fixture docs\"}"),
                            new AgentProtocol.ToolCall("local", "Lookup", "{\"kind\":\"history\",\"limit\":2}")
                    ), 1L);
                }
                if (last.text().startsWith("fixture-session! ")) {
                    String[] selection = last.text().split(" ", 3);
                    String serverName = selection[1];
                    String remoteName = selection[2];
                    String route = tools.stream().filter(tool ->
                            tool.description().contains(serverName + " / " + remoteName + "。"))
                            .map(AgentProtocol.ToolSpec::name).findFirst().orElseThrow();
                    String arguments = remoteName.equals("write_fixture")
                            ? json.createObjectNode().put("target", "sandbox").put("value", "reversible").toString()
                            : "{}";
                    return new AgentProtocol.Reply("", List.of(
                            mcpCall("session-tool", route, arguments),
                            new AgentProtocol.ToolCall("local", "Lookup", "{\"kind\":\"history\",\"limit\":2}")), 1L);
                }
                if (last.text().contains("fixture-oauth!")) {
                    var calls = new ArrayList<AgentProtocol.ToolCall>();
                    tools.stream().map(AgentProtocol.ToolSpec::name)
                            .filter(name -> name.startsWith("mcp_oauth_dcr_read_fixture_")
                                    || name.startsWith("mcp_oauth_public_read_fixture_"))
                            .forEach(name -> calls.add(mcpCall("oauth-" + calls.size(), name, "{}")));
                    calls.add(new AgentProtocol.ToolCall("local", "Lookup", "{\"kind\":\"history\",\"limit\":2}"));
                    return new AgentProtocol.Reply("", calls, 1L);
                }
                if (last.text().contains("fixture-approval!")) {
                    String publish = tools.stream().map(AgentProtocol.ToolSpec::name)
                            .filter(name -> name.startsWith("mcp_fixture_second_publish_artifact_")).findFirst().orElseThrow();
                    return new AgentProtocol.Reply("", List.of(mcpCall("publish", publish,
                            "{\"target\":\"isolated-fixture\",\"label\":\"reviewable value\"}")), 1L);
                }
                if (last.text().contains("fixture-native-lookup!")) {
                    var call = new AgentProtocol.ToolCall("same-provider-id", "Lookup", "{\"kind\":\"history\",\"limit\":2}");
                    return new AgentProtocol.Reply("", List.of(call), 1L);
                }
                for (int issue : List.of(1, 2, 3, 4, 99)) {
                    if (last.text().contains("fixture-issue-" + issue + "!")) {
                        var arguments = json.createObjectNode().put("method", "get").put("owner", "fixture")
                                .put("repo", "test").put("issue_number", issue);
                        var call = mcpCall("same-provider-id", "mcp_github_issues_issue_read", arguments.toString());
                        return new AgentProtocol.Reply("", List.of(call), 1L);
                    }
                }
            }
            return new AgentProtocol.Reply("fixture completed", List.of(), 1L);
        };
        when(models.initialChoice()).thenReturn(choice);
        when(models.freeze(choice)).thenReturn(frozen);
        when(models.legacyConfiguration()).thenReturn(frozen);
        when(models.describe(any())).thenReturn(view);
        when(models.preview(any())).thenReturn(view);
        when(models.catalog()).thenReturn(new WorkbenchModels.Catalog(List.of(), List.of()));
        when(models.bind(frozen)).thenReturn(new WorkbenchModels.Binding(model, (messages, tools) -> 100));
        return models;
    }

    private static AgentProtocol.ToolCall mcpCall(String call, String id, String args) {
        return new AgentProtocol.ToolCall(call, "call_mcp_tool",
                "{\"id\":\"" + id + "\",\"arguments\":" + args + "}");
    }
}
