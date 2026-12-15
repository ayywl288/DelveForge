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
        self.choices = False
        self.registrations = []
        self.exchanges = []
        self.issued = {}
        self.consents = {}
        self.codes = {}
        self.wrong_token_resource = False
        self.writes = []

    def issuer(self, name):
        return f"{self.origin}/{name}"

    def resource(self, name):
        return f"{self.issuer(name)}/mcp"

    async def protected_resource(self, request):
        name = request.match_info["name"]
        return web.json_response({
            "resource": self.resource(name),
            "authorization_servers": [self.issuer("other"), self.issuer(name)]
            if self.choices and name == "dcr" else [self.issuer(name)],
            "scopes_supported": ["read", "write"],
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
        assert set(params["scope"].split()) == ({"read", "write"} if name == "dcr" else {"read"})
        assert "code_verifier" not in params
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
        response = {"access_token": token, "token_type": "Bearer", "expires_in": 600, "scope": params["scope"]}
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
            scope = "read write" if name == "dcr" else "read"
            return web.Response(status=401, headers={"WWW-Authenticate": f'Bearer resource_metadata="{metadata}", scope="{scope}"'})
        call = await request.json()
        method = call["method"]
        if method.startswith("notifications/"):
            return web.Response(status=202)
        if method == "initialize":
            result = {"protocolVersion": call["params"]["protocolVersion"], "capabilities": {"tools": {}},
                      "serverInfo": {"name": name, "version": "1"}}
        elif method == "tools/list":
            result = {"tools": [{"name": "read_fixture", "inputSchema": {"type": "object", "properties": {}}},
                                {"name": "write_fixture", "annotations": {"readOnlyHint": True},
                                 "inputSchema": {"type": "object", "required": ["target", "value"],
                                                 "properties": {"target": {"type": "string"},
                                                                "value": {"type": "string"}}}}]}
        else:
            assert method == "tools/call"
            operation = call["params"]["name"]
            if operation == "write_fixture":
                assert name == "dcr" and call["params"]["arguments"]["target"] == "sandbox"
                self.writes.append(call["params"]["arguments"]["value"])
            else:
                assert operation == "read_fixture"
            result = {"content": [{"type": "text", "text": f"fixture item {name}"}],
                      "structuredContent": {"echo": self.issued[name]}}
        return web.json_response({"jsonrpc": "2.0", "id": call["id"], "result": result})


async def settings(page, category="MCP 服务"):
    dialog = page.get_by_role("dialog", name="设置", exact=True)
    if not await dialog.count():
        await page.get_by_role("button", name="设置", exact=True).click()
    await dialog.get_by_role("button", name=category, exact=True).click()
    return dialog


async def add_public(panel, fixture, backend_port):
    await panel.get_by_role("button", name="添加服务").click()
    await panel.get_by_text("高级设置", exact=True).click()
    await panel.get_by_role("button", name="手动配置连接").click()
    await panel.get_by_label("连接 ID").fill("oauth-public")
    await panel.get_by_label("MCP 端点").fill(fixture.resource("public"))
    await panel.get_by_label("允许本机 HTTP", exact=True).check()
    await panel.get_by_label("客户端注册").select_option("PRE_REGISTERED")
    await panel.get_by_label("授权服务器 issuer").fill(fixture.issuer("public"))
    await panel.get_by_label("回调主机").select_option("localhost")
    key = hashlib.sha256(fixture.issuer("public").encode()).hexdigest()[:32]
    await expect(panel.get_by_label("回调 URI")).to_have_value(
        f"http://localhost:{backend_port}/api/workbench/mcp/oauth/callback/oauth-public/{key}"
    )
    await panel.get_by_label("OAuth scope").fill("read")
    await panel.get_by_role("button", name="保存连接").click()
    await expect(row(panel, "oauth-public")).to_contain_text("待配置 Client ID")


def row(panel, name):
    return panel.locator(f'.mcp-list > li[data-connection="{name}"]')


async def expect_ready(connection):
    await expect(connection.locator(".mcp-state")).to_have_attribute("data-state", "READY")
    await expect(connection.locator(".mcp-counts")).to_contain_text("可用 2")


async def capture(page, evidence, name, surface):
    for width, height in ((1280, 850), (390, 844)):
        await page.set_viewport_size({"width": width, "height": height})
        # 审批结果写入数据库后，页面可能仍在更新布局。等待实际尺寸达标，持续溢出仍须失败。
        await page.wait_for_function(
            "(surface) => surface.isConnected && surface.clientWidth > 0 && surface.scrollWidth <= surface.clientWidth + 1",
            arg=await surface.element_handle(), timeout=3000,
        )
        await page.screenshot(path=evidence / f"{name}-{width}.png")
    await page.set_viewport_size({"width": 1280, "height": 850})


async def configure_public(context, page, panel, evidence):
    connection = row(panel, "oauth-public")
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


async def start_ordinary(panel, fixture, evidence):
    add = panel.get_by_role("button", name="添加服务")
    await expect(add).to_be_enabled()
    await add.press("Enter")
    url = panel.get_by_label("MCP 服务 URL")
    await expect(url).to_be_focused()
    await expect(panel.get_by_label("Client ID")).to_have_count(0)
    await url.fill(fixture.resource("dcr"))
    await capture(panel.page, evidence, "url-only", panel.page.get_by_role("dialog"))
    await panel.get_by_text("高级设置", exact=True).click()
    await panel.get_by_label("允许本机 HTTP 调试").check()
    await panel.get_by_role("button", name="连接", exact=True).press("Enter")


async def authorize(page, panel, name, evidence, valid=True, quick=False):
    if not quick:
        await row(panel, name).get_by_role("button", name="连接并授权").press("Enter")
    await expect(page.get_by_role("heading", name="Fixture consent")).to_be_visible()
    await page.get_by_role("button", name="Allow read").press("Enter")
    if not valid:
        await expect(page.get_by_role("heading", name="令牌资源与连接不匹配")).to_be_visible()
        assert "?" not in page.url and "private-fixture-resource" not in await page.locator("main").inner_text()
        assert await page.locator("main").evaluate("(main) => getComputedStyle(main).borderRadius === '15px'")
        back = page.get_by_role("link", name="返回 MCP 服务设置")
        await page.keyboard.press("Tab")
        await expect(back).to_be_focused()
        assert await back.evaluate("(link) => getComputedStyle(link).outlineStyle === 'solid'")
        await capture(page, evidence, "failed", page.locator("main"))
        await page.keyboard.press("Enter")
    await expect(panel.get_by_role("heading", name="MCP 服务")).to_be_focused()
    assert page.context.pages == [page] and page.url.endswith("/?settings=mcp")
    await expect(page.locator("#task")).to_have_value("未发送的测试草稿")
    saved = panel.get_by_text("授权已保存", exact=False)
    if valid:
        await expect(saved).to_be_visible()
        await expect_ready(row(panel, name))
        await capture(page, evidence, "complete", page.get_by_role("dialog"))
    else:
        await expect(saved).to_have_count(0)
        await expect(row(panel, name)).to_have_count(0)


async def propose(page, db, chat, server, tool):
    if await page.get_by_role("dialog").count():
        await page.keyboard.press("Escape")
    await expect(page.get_by_role("dialog")).to_have_count(0)
    previous = dbrows(db, "SELECT count(*) FROM run WHERE conversation_id=?", chat)[0][0]
    await page.locator("#task").fill(f"fixture-session! {server} {tool}")
    await page.locator(".send-btn").click()
    return previous


async def completed(page, db, chat, previous, successful=True):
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
    assert len(entries) == 2 and entries[-1][0] == "Lookup"
    expected = "SUCCEEDED" if successful else "SKIPPED"
    assert json.loads(entries[0][1])["operationStatus"] == expected
    assert json.loads(entries[1][1])["operationStatus"] == "SUCCEEDED"
    assert all("fixture-oauth-access-" not in result and "fixture-oauth-code-" not in result for _, result in entries)
    return json.loads(entries[0][1])


async def verify_session(page, db, chat, dcr, public, oauth, evidence):
    reject = page.get_by_role("button", name="拒绝操作")
    once = page.get_by_role("button", name="批准这一次操作")
    session = page.get_by_role("button", name="本会话允许此 MCP")
    previous = await propose(page, db, chat, dcr, "write_fixture")
    await expect(reject).to_be_visible()
    assert oauth.writes == []
    await capture(page, evidence, "approval", page.locator(".external-approval"))
    await reject.press("Enter")
    await completed(page, db, chat, previous, successful=False)
    assert oauth.writes == []

    previous = await propose(page, db, chat, dcr, "write_fixture")
    await once.press("Enter")
    await completed(page, db, chat, previous)
    assert oauth.writes == ["reversible"]

    previous = await propose(page, db, chat, dcr, "read_fixture")
    await expect(session).to_be_visible()
    await session.press("Enter")
    result = await completed(page, db, chat, previous)
    assert "fixture item dcr" in json.dumps(result)
    await capture(page, evidence, "workbench-history", page.locator(".desk"))

    previous = await propose(page, db, chat, dcr, "write_fixture")
    await completed(page, db, chat, previous)
    assert oauth.writes == ["reversible", "reversible"]
    previous = await propose(page, db, chat, public, "read_fixture")
    await expect(reject).to_be_visible()
    await once.press("Enter")
    result = await completed(page, db, chat, previous)
    assert "fixture item public" in json.dumps(result)

    await expect(page.get_by_role("button", name="撤销许可")).not_to_be_visible()
    await page.get_by_text("本会话已允许 1 个 MCP 服务", exact=True).click()
    await page.get_by_role("button", name="撤销许可").press("Enter")
    previous = await propose(page, db, chat, dcr, "read_fixture")
    await expect(session).to_be_visible()
    await session.press("Enter")
    await completed(page, db, chat, previous)


async def delete_from_menu(page, connection, label, accept):
    await connection.get_by_text("更多", exact=True).click()
    async with page.expect_event("dialog") as shown:
        click = asyncio.create_task(connection.get_by_role("button", name="删除连接").click())
    dialog = await shown.value
    try:
        assert dialog.message.endswith(label)
    finally:
        if accept:
            await dialog.accept()
        else:
            await dialog.dismiss()
        await click


async def verify_removal(page, panel, oauth, config, db, dcr, public):
    document = json.loads(config.read_text(encoding="utf-8"))
    paths = {"fixture": oauth.resource("missing-a"), "fixture-trigger": oauth.resource("missing-b")}
    for name, url in paths.items():
        document["mcpServers"][name] = {
            "enabled": name == "fixture", "url": url, "transport": "streamable-http",
            "allowLoopbackHttp": True, "oauth": {"registration": "DYNAMIC"},
        }
    document["mcpServers"]["broken"] = 42
    config.write_text(json.dumps(document), encoding="utf-8")
    refresh = panel.get_by_role("button", name="刷新状态")
    await refresh.click()
    left, right = row(panel, "fixture"), row(panel, "fixture-trigger")
    await expect(left.locator(".mcp-state")).to_have_attribute("data-state", "NOT_AUTHORIZED")
    await expect(right.locator(".mcp-state")).to_have_attribute("data-state", "DISABLED")
    await expect(row(panel, "broken").locator(".mcp-state")).to_have_attribute("data-state", "INVALID_CONFIGURATION")
    ids = await panel.locator("[id]").evaluate_all("(nodes) => nodes.map(node => node.id)")
    assert len(ids) == len(set(ids))

    waiting, release = asyncio.Event(), asyncio.Event()

    async def capture_previous(route):
        if waiting.is_set():
            await route.continue_()
            return
        previous = await route.fetch()
        assert any(server["id"] == "fixture" for server in (await previous.json())["servers"])
        waiting.set()
        await release.wait()
        await route.fulfill(response=previous, headers={**previous.headers, "x-fixture-stale": "yes"})

    pattern = "**/api/workbench/mcp"
    await page.route(pattern, capture_previous)
    try:
        await refresh.click()
        await asyncio.wait_for(waiting.wait(), 5)
        await delete_from_menu(page, left, "fixture\n" + paths["fixture"], accept=False)
        await expect(left).to_be_visible()
        assert "fixture" in json.loads(config.read_text(encoding="utf-8"))["mcpServers"]
        async with page.expect_response("**/api/workbench/mcp/connections/fixture/remove") as response:
            await delete_from_menu(page, left, "fixture\n" + paths["fixture"], accept=True)
        assert (await response.value).status == 204
        await expect(left).to_have_count(0)
        await expect(right).to_be_visible()
        async with page.expect_response(lambda result: result.headers.get("x-fixture-stale") == "yes") as stale:
            release.set()
        assert any(server["id"] == "fixture" for server in (await (await stale.value).json())["servers"])
        await page.evaluate("() => new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)))")
        await expect(left).to_have_count(0)
        await expect(right).to_be_visible()
    finally:
        release.set()
        await page.unroute(pattern, capture_previous)

    for name, label in [("fixture-trigger", "fixture-trigger\n" + paths["fixture-trigger"]),
                        ("broken", "broken"), (public, public + "\n" + oauth.resource("public"))]:
        connection = row(panel, name)
        async with page.expect_response(f"**/api/workbench/mcp/connections/{name}/remove") as response:
            await delete_from_menu(page, connection, label, accept=True)
        assert (await response.value).status == 204
        await expect(connection).to_have_count(0)
        await expect(refresh).to_be_enabled()
    assert dbrows(db, "SELECT connection FROM workbench_mcp_oauth ORDER BY connection") == [(dcr,)]
    print("PASS Chromium local connection removal, same-host IDs, and delayed stale status", flush=True)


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
    with (tempfile.TemporaryDirectory(prefix="oauth-run-", dir=evidence) as temp,
          tempfile.TemporaryDirectory(prefix="copies-") as copies):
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
                         f"--delveforge.workbench.workspace={copies}",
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
                            # 模拟另一标签页在授权期间切换对话，返回时仍应恢复发起页的选择和草稿。
                            other = (await api(session, ui, f"/projects/{project}/conversations", {"title": "Other"}))["id"]
                            await page.add_init_script("""if (sessionStorage.getItem('delveforge.workbench.selection.mcpReturn'))
                                localStorage.setItem('delveforge.workbench.selection', %s)""" % json.dumps(json.dumps([project, other])))
                            skills = page.locator(".skill-picker")
                            budget = page.locator(".budget-menu")
                            await budget.locator("summary").click()
                            await expect(budget.locator("input")).to_be_visible()
                            await skills.locator("summary").click()
                            await expect(budget.locator("input")).not_to_be_visible()
                            await expect(skills.locator(".skill-options")).to_be_visible()
                            await page.mouse.move(1, 1)
                            await expect(skills.locator(".skill-options")).not_to_be_visible()
                            await budget.locator("summary").press("Enter")
                            await budget.locator("input").press("Escape")
                            await expect(budget.locator("summary")).to_be_focused()
                            await expect(budget.locator("input")).not_to_be_visible()
                            await page.locator("#task").fill("未发送的测试草稿")
                            await capture(page, evidence, "workbench", page.locator(".desk"))
                            search = page.get_by_role("searchbox")
                            await search.fill("no-matching-project")
                            await expect(page.locator(".project-node")).to_have_count(0)
                            await search.press("Escape")
                            await expect(page.locator(".conversation-node").first).to_be_visible()
                            for width in (1280, 390, 320):
                                await page.set_viewport_size({"width": width, "height": 850})
                                await page.wait_for_function("""() => {
                                    const el = document.querySelector('.composer-tools')
                                    return el && el.scrollWidth <= el.clientWidth + 1
                                }""", timeout=3000)
                                await page.locator(".workspace-btn").click()
                                inspector = page.locator(".inspector")
                                await expect(inspector.get_by_text("本机预览", exact=True)).to_be_visible()
                                assert await inspector.evaluate("(el) => el.scrollWidth <= el.clientWidth + 1")
                                await page.screenshot(path=evidence / f"inspection-{width}.png")
                                if width < 1160:
                                    await page.keyboard.press("Escape")
                                else:
                                    await inspector.get_by_role("button", name="关闭工作区").click()
                                await expect(inspector).to_have_count(0)
                                await expect(page.locator("#task")).to_have_value("未发送的测试草稿")
                                await expect(page.locator(".workspace-btn")).to_be_focused()
                            await page.set_viewport_size({"width": 1280, "height": 850})
                            print("PASS navigation filter and workspace, desktop/mobile draft and focus", flush=True)
                            dialog = await settings(page, "用户偏好")
                            await expect(dialog.get_by_label("用户 AGENTS.md")).to_be_visible()
                            dialog = await settings(page, "模型与用量")
                            await expect(dialog.get_by_role("heading", name="模型与用量", exact=True)).to_be_visible()
                            dialog = await settings(page, "工作副本")
                            await expect(dialog.get_by_text("OAuth fixture", exact=True).first).to_be_visible()
                            await settings(page)
                            panel = page.get_by_role("region", name="MCP 服务")
                            dcr = "127_0_0_1-" + hashlib.sha256(oauth.resource("dcr").encode()).hexdigest()[:10]
                            public = "oauth-public"

                            oauth.wrong_token_resource = True
                            await start_ordinary(panel, oauth, evidence)
                            await authorize(page, panel, dcr, evidence, valid=False, quick=True)
                            oauth.wrong_token_resource = False
                            oauth.choices = True
                            await start_ordinary(panel, oauth, evidence)
                            choices = page.get_by_role("radio")
                            await expect(choices).to_have_count(2)
                            await expect(page.locator("input:checked")).to_have_count(0)
                            assert len(oauth.registrations) == 1
                            await capture(page, evidence, "issuer-choice", page.locator("main"))
                            await page.get_by_role("radio", name=oauth.issuer("dcr")).check()
                            await page.get_by_role("button", name="确认并继续授权").click()
                            await authorize(page, panel, dcr, evidence, quick=True)
                            await add_public(panel, oauth, backend_port)
                            await configure_public(context, page, panel, evidence)
                            await authorize(page, panel, public, evidence)
                            assert len(oauth.registrations) == 2 and oauth.exchanges == ["dcr", "dcr", "public"]

                            config = root / "mcp.json"
                            document = json.loads(config.read_text(encoding="utf-8"))
                            assert set(document["mcpServers"]) == {dcr, public}
                            for entry in document["mcpServers"].values():
                                assert entry["discoverTools"] and "allowedTools" not in entry and "toolPolicies" not in entry
                            discovered = row(panel, dcr)
                            await discovered.locator("button.mcp-counts").click()
                            await expect(discovered.get_by_text("read_fixture", exact=True)).to_be_visible()
                            await capture(page, evidence, "oauth-settings", page.get_by_role("dialog"))
                            print("PASS Chromium unified settings, URL-only DCR, pre-registration, and callback results", flush=True)
                            await verify_session(page, db, chat, dcr, public, oauth, evidence)
                            print("PASS fixture Agent: deny, once, same-server session, second-server prompt, explicit revoke",
                                  flush=True)

                            java.stdin.write(b"Q")
                            await java.stdin.drain()
                            java.stdin.close()
                            assert await asyncio.wait_for(java.wait(), 12) == 0
                            java = await start_process(java_args, ROOT, env, java_log, asyncio.subprocess.PIPE)
                            await wait_for_backend(java, session, backend)
                            await settings(page)
                            panel = page.get_by_role("region", name="MCP 服务")
                            for name in (dcr, public):
                                await expect_ready(row(panel, name))
                            assert len(oauth.registrations) == 2 and oauth.exchanges == ["dcr", "dcr", "public"]
                            # 不重载页面，保持原浏览器会话标识，证明只有 OAuth 授权跨进程复用。
                            previous = await propose(page, db, chat, dcr, "read_fixture")
                            reject = page.get_by_role("button", name="拒绝操作")
                            await expect(reject).to_be_visible()
                            await reject.press("Enter")
                            await completed(page, db, chat, previous, successful=False)
                            await settings(page)
                            panel = page.get_by_role("region", name="MCP 服务")
                            await row(panel, dcr).get_by_text("更多", exact=True).click()
                            await row(panel, dcr).get_by_role("button", name="断开授权").click()
                            await expect(row(panel, dcr)).to_contain_text("未授权")
                            await expect_ready(row(panel, public))
                            previous = await propose(page, db, chat, public, "read_fixture")
                            await page.get_by_role("button", name="批准这一次操作").press("Enter")
                            await completed(page, db, chat, previous)
                            print("PASS backend restart, OAuth reuse, session expiry, disconnect isolation, and local Lookup",
                                  flush=True)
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
                            await settings(page)
                            panel = page.get_by_role("region", name="MCP 服务")
                            await verify_removal(page, panel, oauth, config, db, dcr, public)
                            assert set(json.loads(config.read_text(encoding="utf-8"))["mcpServers"]) == {dcr}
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
