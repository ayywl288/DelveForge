"""Chromium 验证两种 MCP OAuth 注册路径。工作台和 Agent 为真实进程，远端服务和模型为回环夹具。"""
import argparse
import asyncio
import base64
import hashlib
import html
import json
import os
from pathlib import Path
import shutil
import tempfile
from urllib.parse import urlencode
from uuid import uuid4
from xml.etree import ElementTree

from aiohttp import ClientSession, web
from playwright.async_api import async_playwright, expect

from verify_integrated_browser import (
    ROOT, Loopback, api, browser_page, child_environment, dbrows, free_port, process_log_tail,
    start_process, stop_process, wait_for_backend,
)


class OAuthFixture:
    def __init__(self):
        self.origin = None
        self.registrations = []
        self.exchanges = []
        self.issued = {}
        self.consents = {}
        self.codes = {}
        self.wrong_token_resource = False

    def issuer(self, name):
        return f"{self.origin}/{name}"

    def resource(self, name):
        return f"{self.issuer(name)}/mcp"

    async def protected_resource(self, request):
        name = request.match_info["name"]
        return web.json_response({
            "resource": self.resource(name), "authorization_servers": [self.issuer(name)],
            "scopes_supported": ["read"],
        })

    async def metadata(self, request):
        name = request.match_info["name"]
        issuer = self.issuer(name)
        data = {
            "issuer": issuer, "authorization_endpoint": issuer + "/authorize", "token_endpoint": issuer + "/token",
            "response_types_supported": ["code"], "grant_types_supported": ["authorization_code"],
            "code_challenge_methods_supported": ["S256"],
            "token_endpoint_auth_methods_supported": ["none"] if name == "dcr" else ["client_secret_basic"],
            "authorization_response_iss_parameter_supported": name == "dcr",
        }
        if name == "dcr":
            data["registration_endpoint"] = issuer + "/register"
        return web.json_response(data)

    async def registration(self, request):
        data = await request.json()
        assert data["token_endpoint_auth_method"] == "none" and data["application_type"] == "native"
        assert data["response_types"] == ["code"]
        self.registrations.append(data["redirect_uris"][0])
        return web.json_response({"client_id": "fixture-dynamic-client", **data}, status=201)

    async def consent(self, request):
        name = request.match_info["name"]
        params = dict(request.query)
        client = "fixture-dynamic-client" if name == "dcr" else "fixture-public-client"
        assert params["client_id"] == client and params["resource"] == self.resource(name)
        assert params["response_type"] == "code" and params["code_challenge_method"] == "S256"
        assert params["scope"] == "read" and "code_verifier" not in params
        if name == "dcr":
            assert params["redirect_uri"] == self.registrations[-1]
        ticket = uuid4().hex
        self.consents[ticket] = (name, params)
        return web.Response(text=(
            '<form method="post"><h1>Fixture consent</h1>'
            f'<input type="hidden" name="ticket" value="{html.escape(ticket)}"><button>Allow read</button></form>'
        ), content_type="text/html")

    async def allow(self, request):
        name, params = self.consents.pop((await request.post())["ticket"])
        assert name == request.match_info["name"]
        code = "fixture-oauth-code-" + uuid4().hex
        self.codes[code] = (name, params)
        query = {"state": params["state"], "code": code}
        if name == "dcr":
            query["iss"] = self.issuer(name)
        raise web.HTTPSeeOther(params["redirect_uri"] + "?" + urlencode(query))

    async def token(self, request):
        name = request.match_info["name"]
        form = await request.post()
        expected_name, params = self.codes.pop(form["code"])
        assert name == expected_name and form["grant_type"] == "authorization_code"
        assert form["client_id"] == params["client_id"] and form["redirect_uri"] == params["redirect_uri"]
        assert request.headers.get("Authorization") is None and "client_secret" not in form
        digest = hashlib.sha256(form["code_verifier"].encode()).digest()
        assert base64.urlsafe_b64encode(digest).decode().rstrip("=") == params["code_challenge"]
        assert form["resource"] == params["resource"]
        self.exchanges.append(name)
        token = "fixture-oauth-access-" + name + "-" + uuid4().hex
        response = {"access_token": token, "token_type": "Bearer", "expires_in": 600, "scope": "read"}
        if self.wrong_token_resource:
            response["resource"] = self.resource(name) + "/private-fixture-resource"
        else:
            self.issued[name] = token
        return web.json_response(response)

    async def mcp(self, request):
        name = request.match_info["name"]
        bearer = request.headers.get("Authorization")
        if name not in self.issued or bearer != "Bearer " + self.issued[name]:
            metadata = f"{self.origin}/.well-known/oauth-protected-resource/{name}/mcp"
            return web.Response(status=401, headers={"WWW-Authenticate": f'Bearer resource_metadata="{metadata}", scope="read"'})
        call = await request.json()
        method = call["method"]
        if method.startswith("notifications/"):
            return web.Response(status=202)
        if method == "initialize":
            result = {"protocolVersion": call["params"]["protocolVersion"], "capabilities": {"tools": {}},
                      "serverInfo": {"name": name, "version": "1"}}
        elif method == "tools/list":
            result = {"tools": [{"name": "read_fixture", "inputSchema": {"type": "object", "properties": {}}},
                                {"name": "unclassified_write", "annotations": {"readOnlyHint": True},
                                 "inputSchema": {"type": "object", "properties": {}}}]}
        else:
            assert method == "tools/call" and call["params"]["name"] == "read_fixture"
            result = {"content": [{"type": "text", "text": f"fixture item {name}"}],
                      "structuredContent": {"echo": self.issued[name]}}
        return web.json_response({"jsonrpc": "2.0", "id": call["id"], "result": result})


async def add_connection(panel, fixture, name, backend_port):
    await panel.get_by_role("button", name="添加连接").click()
    await panel.get_by_label("连接 ID").fill("oauth-" + name)
    await panel.get_by_label("MCP 端点").fill(fixture.resource(name))
    await panel.get_by_label("允许本机 HTTP").check()
    if name == "public":
        await panel.get_by_label("客户端注册").select_option("PRE_REGISTERED")
        await panel.get_by_label("授权服务器 issuer").fill(fixture.issuer(name))
        await panel.get_by_label("回调主机").select_option("localhost")
        key = hashlib.sha256(fixture.issuer(name).encode()).hexdigest()[:32]
        await expect(panel.get_by_label("回调 URI")).to_have_value(
            f"http://localhost:{backend_port}/api/workbench/mcp/oauth/callback/oauth-public/{key}"
        )
    await panel.get_by_label("OAuth scope").fill("read")
    await panel.get_by_role("button", name="保存连接").click()
    expected = "待配置 Client ID" if name == "public" else "未授权"
    await expect(row(panel, name)).to_contain_text(expected)


def row(panel, name):
    return panel.locator(".mcp-list > li").filter(has_text="oauth-" + name)


async def capture(page, evidence, name, surface):
    for width, height in ((1280, 850), (390, 844)):
        await page.set_viewport_size({"width": width, "height": height})
        assert await surface.evaluate("(surface) => surface.scrollWidth <= surface.clientWidth + 1")
        await page.screenshot(path=evidence / f"{name}-{width}.png")
    await page.set_viewport_size({"width": 1280, "height": 850})


async def configure_public(context, page, panel, evidence):
    connection = row(panel, "public")
    await expect(connection.get_by_role("button", name="连接并授权")).to_have_count(0)
    await capture(page, evidence, "needs-client-id", page.get_by_role("dialog"))
    configure = connection.get_by_role("button", name="配置 Client ID")
    await configure.press("Enter")
    client_id = panel.get_by_role("textbox", name="Client ID", exact=True)
    await expect(client_id).to_be_focused()
    await expect(client_id).to_have_value("")
    copy = panel.get_by_role("button", name="复制回调 URI")
    await context.grant_permissions(["clipboard-write"])
    await client_id.press("Shift+Tab")
    await expect(copy).to_be_focused()
    await copy.press("Enter")
    await expect(panel.get_by_role("status")).to_have_text("已复制回调 URI")
    await capture(page, evidence, "preset-editor", page.get_by_role("dialog"))
    await panel.get_by_role("button", name="取消", exact=True).press("Enter")
    await expect(configure).to_be_focused()
    await configure.press("Enter")
    await client_id.fill("fixture-public-client")
    await panel.get_by_role("button", name="保存连接").press("Enter")
    await expect(connection).to_contain_text("未授权")


async def authorize(context, page, panel, name, evidence, action="连接并授权", valid=True):
    async with context.expect_page() as opened:
        await row(panel, name).get_by_role("button", name=action).press("Enter")
    consent = await opened.value
    await expect(consent.get_by_role("heading", name="Fixture consent")).to_be_visible()
    await consent.get_by_role("button", name="Allow read").press("Enter")
    title = "授权已保存" if valid else "令牌资源与连接不匹配"
    await expect(consent.get_by_role("heading", name=title)).to_be_visible()
    assert "?" not in consent.url and "private-fixture-resource" not in await consent.locator("main").inner_text()
    assert await consent.locator("main").evaluate("(main) => getComputedStyle(main).borderRadius === '15px'")
    back = consent.get_by_role("link", name="返回 DelveForge 工作台")
    await consent.keyboard.press("Tab")
    await expect(back).to_be_focused()
    assert await back.evaluate("(link) => getComputedStyle(link).outlineStyle === 'solid'")
    await capture(consent, evidence, "complete" if valid else "failed", consent.locator("main"))
    await consent.keyboard.press("Enter")
    panel = consent.get_by_role("region", name="MCP 连接")
    await expect(panel.get_by_role("heading", name="MCP 连接")).to_be_focused()
    if valid:
        await expect(row(panel, name)).to_contain_text("已就绪 · 1 个可用工具")
    else:
        await expect(row(panel, name)).to_contain_text("令牌资源与连接不匹配")
        await expect(row(panel, name).get_by_text("已发现工具", exact=False)).to_have_count(0)
    await page.close()
    return consent, panel


async def run_agent(page, db, chat, expected):
    previous = dbrows(db, "SELECT count(*) FROM run WHERE conversation_id=?", chat)[0][0]
    await page.keyboard.press("Escape")
    await page.locator("#task").fill("fixture-oauth!")
    await page.locator(".send-btn").click()
    async with asyncio.timeout(12):
        while True:
            states = dbrows(db, "SELECT state FROM run WHERE conversation_id=? ORDER BY rowid", chat)
            if len(states) > previous and states[-1] == ("COMPLETED",):
                break
            await asyncio.sleep(.1)
    await expect(page.locator(".state-chip")).to_have_text("已完成")
    entries = dbrows(db, """
        SELECT i.name,i.result FROM invocation i JOIN run r ON r.id=i.run_id
        WHERE r.id=(SELECT id FROM run WHERE conversation_id=? ORDER BY rowid DESC LIMIT 1)
        ORDER BY i.position
        """, chat)
    assert len(entries) == len(expected) + 1 and entries[-1][0] == "Lookup", [name for name, _ in entries]
    assert {next(tag for tag in expected if name.startswith(f"mcp_oauth_{tag}_read_fixture_"))
            for name, _ in entries[:-1]} == set(expected)
    assert all(json.loads(result)["operationStatus"] == "SUCCEEDED" for _, result in entries)
    assert all("fixture-oauth-access-" not in result and "fixture-oauth-code-" not in result for _, result in entries)
    return [name for name, _ in entries]


async def verify(chromium, evidence):
    report = ROOT / "backend/delveforge-app/target/surefire-reports/TEST-com.ayywl.delveforge.workbench.WorkbenchApplicationTest.xml"
    props = ElementTree.parse(report).getroot().find("properties")
    classpath = next(p.get("value") for p in props if p.get("name") == "java.class.path")
    backend_port, ui_port = free_port(), free_port()
    if ui_port == backend_port:
        ui_port = free_port()
    backend = f"http://127.0.0.1:{backend_port}"
    ui = f"http://127.0.0.1:{ui_port}"
    evidence.mkdir(parents=True, exist_ok=True)
    env = child_environment()
    with tempfile.TemporaryDirectory(prefix="oauth-run-", dir=evidence) as temp:
        root = Path(temp)
        db = root / "control.db"
        async with ClientSession() as session:
            oauth = OAuthFixture()
            legacy = Loopback(backend, session)
            server = web.Application()
            server.router.add_post("/fixture/mcp", legacy.mcp)
            server.router.add_get("/.well-known/oauth-protected-resource/{name}/mcp", oauth.protected_resource)
            server.router.add_get("/.well-known/oauth-authorization-server/{name}", oauth.metadata)
            server.router.add_post("/dcr/register", oauth.registration)
            server.router.add_get("/{name}/authorize", oauth.consent)
            server.router.add_post("/{name}/authorize", oauth.allow)
            server.router.add_post("/{name}/token", oauth.token)
            server.router.add_post("/{name}/mcp", oauth.mcp)
            runner = web.AppRunner(server)
            await runner.setup()
            await web.TCPSite(runner, "127.0.0.1", 0).start()
            fixture_port = runner.addresses[0][1]
            oauth.origin = f"http://127.0.0.1:{fixture_port}"
            java_args = ["java", f"-Djava.io.tmpdir={root}", "-cp", classpath,
                         "com.ayywl.delveforge.infrastructure.workbench.BrowserIntegrationFixture",
                         f"--fixture.port={fixture_port}", f"--server.port={backend_port}",
                         f"--delveforge.workbench.ui-port={ui_port}", f"--delveforge.workbench.directory={root}",
                         "--logging.file.name="]
            with (root / "java.log").open("w+b") as java_log, (root / "vite.log").open("w+b") as vite_log:
                java = await start_process(java_args, ROOT, env, java_log, asyncio.subprocess.PIPE)
                vite = None
                try:
                    vite = await start_process(["node", "node_modules/vite/bin/vite.js", "--host", "127.0.0.1",
                        "--port", str(ui_port), "--strictPort"], ROOT / "frontend",
                        {**env, "BACKEND_DEV_URL": backend}, vite_log)
                    await wait_for_backend(java, session, backend)
                    await wait_for_backend(vite, session, ui)
                    project = (await api(session, ui, "/projects", {"name": "OAuth fixture"}))["id"]
                    chat = (await api(session, ui, f"/projects/{project}/conversations", {"title": "OAuth fixture"}))["id"]
                    async with async_playwright() as driver:
                        browser = await driver.chromium.launch(executable_path=chromium, headless=True)
                        try:
                            context, page = await browser_page(browser, ui, project, chat)
                            await page.get_by_role("button", name="用户指令与 MCP").click()
                            panel = page.get_by_role("region", name="MCP 连接")
                            for name in ("dcr", "public"):
                                await add_connection(panel, oauth, name, backend_port)
                            await configure_public(context, page, panel, evidence)
                            config = root / "mcp.json"
                            document = json.loads(config.read_text(encoding="utf-8"))
                            for entry in document["mcpServers"].values():
                                entry.update(allowedTools=["read_fixture"], toolPolicies={"read_fixture": "ALLOW"})
                            config.write_text(json.dumps(document), encoding="utf-8")
                            refresh = panel.get_by_role("button", name="刷新状态")
                            await refresh.click()
                            await expect(refresh).to_be_enabled()
                            oauth.wrong_token_resource = True
                            page, panel = await authorize(context, page, panel, "dcr", evidence, valid=False)
                            oauth.wrong_token_resource = False
                            page, panel = await authorize(context, page, panel, "dcr", evidence, action="重新授权")
                            page, panel = await authorize(context, page, panel, "public", evidence)
                            assert len(oauth.registrations) == 1 and oauth.exchanges == ["dcr", "dcr", "public"]
                            discovered = row(panel, "dcr")
                            await discovered.get_by_text("已发现工具（2）").click()
                            await expect(discovered.get_by_text("read_fixture", exact=True)).to_be_visible()
                            for width in (1280, 840, 390):
                                await page.set_viewport_size({"width": width, "height": 900})
                                assert await page.locator("html").evaluate("(root) => root.scrollWidth <= innerWidth")
                                await page.screenshot(path=evidence / f"oauth-settings-{width}.png")
                            await page.set_viewport_size({"width": 1280, "height": 900})
                            print("PASS Chromium setup gating, clipboard, keyboard focus and OAuth result pages", flush=True)
                            print("PASS Chromium OAuth consent, callback, and discovery in both modes", flush=True)
                            print("PASS real Workbench Agent with fixture model and two OAuth endpoints",
                                  await run_agent(page, db, chat, ["dcr", "public"]), flush=True)

                            java.stdin.write(b"Q")
                            await java.stdin.drain()
                            java.stdin.close()
                            assert await asyncio.wait_for(java.wait(), 12) == 0
                            java = await start_process(java_args, ROOT, env, java_log, asyncio.subprocess.PIPE)
                            await wait_for_backend(java, session, backend)
                            await page.reload()
                            panel = page.get_by_role("region", name="MCP 连接")
                            for name in ("dcr", "public"):
                                await expect(row(panel, name)).to_contain_text("已就绪 · 1 个可用工具")
                            assert len(oauth.registrations) == 1 and oauth.exchanges == ["dcr", "dcr", "public"]
                            await row(panel, "dcr").get_by_role("button", name="断开").click()
                            await expect(row(panel, "dcr")).to_contain_text("未授权")
                            await expect(row(panel, "public")).to_contain_text("已就绪 · 1 个可用工具")
                            print("PASS backend restart, OAuth reuse, disconnect isolation and local Lookup",
                                  await run_agent(page, db, chat, ["public"]), flush=True)
                            assert dbrows(db, "PRAGMA integrity_check") == [("ok",)]
                            assert not dbrows(db, "PRAGMA foreign_key_check")
                            assert len(dbrows(db, "SELECT ciphertext FROM workbench_mcp_oauth")) == 2
                            public_data = config.read_bytes()
                            java_log.seek(0)
                            public_data += java_log.read()
                            vite_log.seek(0)
                            public_data += vite_log.read()
                            assert not any(token.encode() in public_data for token in oauth.issued.values())
                            assert b"fixture-oauth-code-" not in public_data
                            assert b"private-fixture-resource" not in public_data
                            assert b"MCP OAuth callback result=token-resource-mismatch" in public_data
                        finally:
                            await browser.close()
                except Exception as failure:
                    for name, log in (("Java", java_log), ("Vite", vite_log)):
                        failure.add_note(f"{name} output:\n{process_log_tail(log)}")
                    raise
                finally:
                    if vite is not None:
                        await stop_process(vite)
                    await stop_process(java)
                    await runner.cleanup()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", default=shutil.which("chromium"))
    parser.add_argument("--evidence", type=Path, default=ROOT / "data/oauth-validation/browser")
    args = parser.parse_args()
    environment = child_environment()
    os.environ.clear()
    os.environ.update(environment)
    asyncio.run(verify(args.chromium, args.evidence.resolve()))
