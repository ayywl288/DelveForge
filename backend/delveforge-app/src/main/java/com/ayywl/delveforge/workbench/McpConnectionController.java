package com.ayywl.delveforge.workbench;

import com.ayywl.delveforge.application.workbench.WorkbenchRejection;
import com.ayywl.delveforge.infrastructure.workbench.McpAuthorizationResult;
import com.ayywl.delveforge.infrastructure.workbench.McpClientManager;
import com.ayywl.delveforge.infrastructure.workbench.McpConnectionSettings;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.Arrays;
import java.util.Map;

@RestController
@RequestMapping("/api/workbench/mcp")
public final class McpConnectionController {
    public record Save(String configRevision, boolean create, McpConnectionSettings connection) {}

    public record Revision(String revision) {}

    private static final Logger LOG = LoggerFactory.getLogger(McpConnectionController.class);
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

    @PostMapping("/connections/connect")
    public ResponseEntity<?> connect(@RequestParam URI url, @RequestParam String configRevision,
            @RequestParam(defaultValue = "false") boolean allowLoopbackHttp,
            @RequestParam(required = false) URI issuer, HttpServletRequest request) {
        try {
            var result = mcp.connect(url, configRevision, allowLoopbackHttp, request.getLocalPort(), issuer);
            return authorizationStep(result, Map.of("url", url.toString(), "configRevision", configRevision,
                    "allowLoopbackHttp", Boolean.toString(allowLoopbackHttp)));
        } catch (WorkbenchRejection failure) {
            return page(HttpStatus.BAD_REQUEST, false, "无法连接 MCP 服务", failure.getMessage());
        }
    }

    @PostMapping("/connections/{id}/authorize")
    public ResponseEntity<?> authorize(@PathVariable String id, @RequestParam String revision,
            @RequestParam(required = false) URI issuer, HttpServletRequest request) {
        try {
            var result = mcp.authorize(id, revision, request.getLocalPort(), issuer);
            return authorizationStep(result, Map.of("revision", revision));
        } catch (WorkbenchRejection failure) {
            return page(HttpStatus.BAD_REQUEST, false, "无法开始授权", failure.getMessage());
        }
    }

    private ResponseEntity<?> authorizationStep(McpClientManager.QuickConnection result, Map<String, String> fields) {
        if (result.issuers().isEmpty()) {
            return redirectToAuthorization(result.redirect());
        }
        StringBuilder form = new StringBuilder("<form method=\"post\">");
        fields.forEach((name, value) -> form.append("""
                <input type="hidden" name="%s" value="%s">
                """.formatted(name, HtmlUtils.htmlEscape(value))));
        for (String candidate : result.issuers()) {
            String escaped = HtmlUtils.htmlEscape(candidate);
            form.append("""
                    <label><input type="radio" name="issuer" required value="%s"> <bdi>%s</bdi></label>
                    """.formatted(escaped, escaped));
        }
        form.append("<button type=submit>确认并继续授权</button></form>");
        return page(HttpStatus.OK, false, "确认 OAuth 授权服务器",
                "服务 " + result.resource() + " 公布了以下授权地址。请核对完整域名和路径，只选择你信任的地址。"
                        + "如需取消，请返回 MCP 服务设置，当前设置不会改变。", form.toString());
    }

    @PostMapping("/connections/{id}/remove")
    public ResponseEntity<Void> remove(@PathVariable String id, @RequestBody Revision request) {
        mcp.removeConnection(id, request.revision());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/connections/{id}/disconnect")
    public ResponseEntity<Void> disconnect(@PathVariable String id, @RequestBody Revision request) {
        mcp.disconnect(id, request.revision());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/oauth/callback/{id}/{issuerKey}")
    public ResponseEntity<Void> callback(@PathVariable String id, HttpServletRequest request) {
        String[] state = request.getParameterValues("state");
        String[] issuer = request.getParameterValues("iss");
        String[] code = request.getParameterValues("code");
        String[] error = request.getParameterValues("error");
        McpAuthorizationResult outcome = McpAuthorizationResult.INVALID_CALLBACK;
        if (state != null && state.length == 1 && single(issuer) && single(code) && single(error)
                && (code == null || error == null)) {
            outcome = mcp.finishAuthorization(id, URI.create(request.getRequestURL().toString()), state[0],
                    first(issuer), first(code), error != null);
        }
        LOG.info("MCP OAuth callback result={}", outcome.slug());
        if (outcome == McpAuthorizationResult.SAVED) {
            return redirect(URI.create(workbench() + "&oauth=saved"));
        }
        return redirect(URI.create(RESULT + outcome.slug()));
    }

    @GetMapping("/oauth/result/{outcome}")
    public ResponseEntity<String> result(@PathVariable String outcome) {
        return Arrays.stream(McpAuthorizationResult.values())
                .filter(result -> result.slug().equals(outcome))
                .findFirst()
                .map(result -> page(HttpStatus.OK, result == McpAuthorizationResult.SAVED,
                        result.title(), result.detail()))
                .orElseGet(() -> page(HttpStatus.NOT_FOUND, false, "授权结果不可用",
                        "返回工作台查看当前连接状态。"));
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

    private URI workbench() {
        return URI.create("http://127.0.0.1:" + uiPort + "/?settings=mcp");
    }

    private ResponseEntity<Void> redirectToAuthorization(URI location) {
        return redirect(location == null ? workbench() : location);
    }

    private ResponseEntity<String> page(HttpStatus status, boolean saved, String title, String detail) {
        return page(status, saved, title, detail, "");
    }

    private ResponseEntity<String> page(HttpStatus status, boolean saved, String title, String detail, String form) {
        String safeTitle = HtmlUtils.htmlEscape(title);
        String html = """
                <!doctype html>
                <html lang="zh-CN">
                <head>
                    <meta charset="utf-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <title>%s · DelveForge</title>
                    <link rel="stylesheet" href="/api/workbench/mcp/oauth/result.css">
                </head>
                <body>
                    <main data-result="%s" aria-labelledby="oauth-result-title">
                        <header>DelveForge</header>
                        <h1 id="oauth-result-title">%s</h1>
                        <p>%s</p>
                        %s
                        <a href="%s">返回 MCP 服务设置</a>
                    </main>
                </body>
                </html>
                """.formatted(safeTitle, form.isEmpty() ? (saved ? "saved" : "failed") : "confirm",
                        safeTitle, HtmlUtils.htmlEscape(detail), form, workbench());
        return ResponseEntity.status(status).contentType(HTML).cacheControl(CacheControl.noStore())
                .header("Referrer-Policy", form.isEmpty() ? "no-referrer" : "same-origin")
                .header("Content-Security-Policy",
                        "default-src 'none'; style-src 'self'; frame-ancestors 'none'; base-uri 'none'")
                .body(html);
    }

    @ExceptionHandler(WorkbenchRejection.class)
    public ResponseEntity<Map<String, String>> rejected(WorkbenchRejection failure) {
        return WorkbenchController.rejectionResponse(failure);
    }
}
