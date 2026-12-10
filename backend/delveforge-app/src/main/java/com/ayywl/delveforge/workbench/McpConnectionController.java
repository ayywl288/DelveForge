package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpClientManager;
import com.ayywl.delveforge.infrastructure.workbench.McpConnectionSettings;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/workbench/mcp")
public final class McpConnectionController {
    public record Save(String configRevision, boolean create, McpConnectionSettings connection) {}

    public record Disconnect(String revision) {}

    private static final String RESULT = "/api/workbench/mcp/oauth/result/";
    private static final MediaType HTML = new MediaType("text", "html", StandardCharsets.UTF_8);

    private final McpClientManager mcp;
    private final int uiPort;

    public McpConnectionController(McpClientManager mcp, @Value("${delveforge.workbench.ui-port:5173}") int uiPort) {
        this.mcp = mcp;
        this.uiPort = uiPort;
    }

    @PostMapping("/connections")
    public ResponseEntity<Void> save(@RequestBody Save request) {
        mcp.saveConnection(request.connection(), request.configRevision(), request.create());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/connections/{id}/authorize")
    public ResponseEntity<?> authorize(@PathVariable String id, @RequestParam String revision,
            HttpServletRequest request) {
        try {
            return redirect(mcp.authorize(id, revision, request.getLocalPort()));
        } catch (WorkbenchRejection failure) {
            return page(HttpStatus.BAD_REQUEST, "无法开始授权", failure.getMessage());
        }
    }

    @PostMapping("/connections/{id}/disconnect")
    public ResponseEntity<Void> disconnect(@PathVariable String id, @RequestBody Disconnect request) {
        mcp.disconnect(id, request.revision());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/oauth/callback/{id}/{issuerKey}")
    public ResponseEntity<Void> callback(@PathVariable String id, HttpServletRequest request) {
        String[] state = request.getParameterValues("state");
        String[] issuer = request.getParameterValues("iss");
        String[] code = request.getParameterValues("code");
        String[] error = request.getParameterValues("error");
        boolean accepted = state != null && state.length == 1 && single(issuer) && single(code) && single(error)
                && (code == null || error == null)
                && mcp.finishAuthorization(id, URI.create(request.getRequestURL().toString()), state[0],
                        first(issuer), first(code), error != null);
        return redirect(URI.create(RESULT + (accepted ? "complete" : "failed")));
    }

    @GetMapping("/oauth/result/{outcome:complete|failed}")
    public ResponseEntity<String> result(@PathVariable String outcome) {
        return "complete".equals(outcome)
                ? page(HttpStatus.OK, "OAuth 授权已保存", "返回工作台查看 MCP 连接状态和工具。")
                : page(HttpStatus.OK, "OAuth 授权未完成", "返回工作台查看连接状态或重新授权。");
    }

    private static boolean single(String[] values) {
        return values == null || values.length == 1;
    }

    private static String first(String[] values) {
        return values == null ? null : values[0];
    }

    private static ResponseEntity<Void> redirect(URI location) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(location).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer").build();
    }

    private ResponseEntity<String> page(HttpStatus status, String title, String detail) {
        String html = """
                <!doctype html>
                <html lang="zh-CN">
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%s · DelveForge</title>
                <main>
                    <h1>%s</h1>
                    <p>%s</p>
                    <p><a href="http://127.0.0.1:%d/?panel=mcp">返回 DelveForge 工作台</a></p>
                </main>
                </html>
                """.formatted(title, title, HtmlUtils.htmlEscape(detail), uiPort);
        return ResponseEntity.status(status).contentType(HTML).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", "no-referrer")
                .header("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; base-uri 'none'")
                .body(html);
    }

    @ExceptionHandler(WorkbenchRejection.class)
    public ResponseEntity<Map<String, String>> rejected(WorkbenchRejection failure) {
        return WorkbenchController.rejectionResponse(failure);
    }
}
