"""真实 Chromium、Vite、MVC 与 SQLite 的联合验收。仅使用回环 MCP、合成令牌和测试模型。

先执行 Maven clean verify、pnpm install，再安装 Playwright、aiohttp 并提供 Chromium。
直接运行本脚本。所有数据库、日志、浏览器上下文与工作副本均为临时资源。
"""
import argparse
import asyncio
import contextlib
import json
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import tempfile
import time
from xml.etree import ElementTree

from aiohttp import ClientConnectorError, ClientPayloadError, ClientSession, web
from playwright.async_api import async_playwright, expect

ROOT = Path(__file__).resolve().parents[3]
SECRET = "synthetic-browser-fixture"


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Gate:
    def __init__(self, chat):
        self.chat = chat
        self.posts = []
        self.ack_ready = [asyncio.Event(), asyncio.Event()]
        self.ack_release = [asyncio.Event(), asyncio.Event()]
        self.connected = 0
        self.pending = asyncio.Event()
        self.disconnect = asyncio.Event()
        self.reconnected = asyncio.Event()
        self.snapshot_release = asyncio.Event()


class Loopback:
    def __init__(self, backend, session):
        self.backend = backend
        self.session = session
        self.gate = None
        self.frames = {}
        self.calls = []
        self.waits = {}
        self.authorized = []
        self.stopping = False

    async def mcp(self, request):
        self.authorized.append(request.headers.get("Authorization") == "Bearer " + SECRET)
        body = await request.json()
        method = body["method"]
        if method.startswith("notifications/"):
            return web.Response(status=202)
        if method == "initialize":
            result = {"protocolVersion": body["params"]["protocolVersion"], "capabilities": {"tools": {}},
                      "serverInfo": {"name": "loopback", "version": "1"}}
        elif method == "tools/list":
            args = {"method": {"type": "string", "enum": ["get", "get_comments"]},
                    "repo": {"type": "string"}, "owner": {"type": "string"}, "issue_number": {"type": "integer"}}
            result = {"tools": [{"name": "issue_read", "inputSchema": {
                "type": "object", "properties": args, "required": list(args)}}]}
        elif method == "tools/call":
            assert body["params"]["name"] == "issue_read"
            number = body["params"]["arguments"]["issue_number"]
            self.calls.append(number)
            if number in self.waits:
                entered, release = self.waits[number]
                entered.set()
                await release.wait()
            result = {"content": [{"type": "text", "text": "fixture issue " + SECRET}], "isError": number == 2}
        else:
            return web.Response(status=405)
        return web.json_response({"jsonrpc": "2.0", "id": body["id"], "result": result})

    async def proxy(self, request):
        try:
            return await self.forward(request)
        except ClientConnectorError:
            if self.stopping:
                raise web.HTTPServiceUnavailable() from None
            raise

    async def forward(self, request):
        headers = {k: v for k, v in request.headers.items() if k.lower() in
                   ("origin", "accept", "content-type", "sec-fetch-site", "last-event-id")}
        body = await request.read()
        async with self.session.request(request.method, self.backend + str(request.rel_url),
                                        headers=headers, data=body) as upstream:
            if request.path.endswith("/events") and upstream.status == 200:
                return await self.stream(request, upstream)
            data = await upstream.read()
            gate = self.gate
            if gate and request.path.endswith("/" + gate.chat + "/messages"):
                n = len(gate.posts)
                gate.posts.append((json.loads(body), json.loads(data), upstream.status))
                if n < 2:
                    gate.ack_ready[n].set()
                    await gate.ack_release[n].wait()
            return web.Response(status=upstream.status, body=data,
                                headers={"Content-Type": upstream.headers.get("Content-Type", "application/json")})

    async def stream(self, request, upstream):
        chat = request.path.split("/")[-2]
        gate = self.gate if self.gate and self.gate.chat == chat else None
        if gate:
            gate.connected += 1
        connection = gate.connected if gate else 0
        response = web.StreamResponse(headers={"Content-Type": "text/event-stream", "Cache-Control": "no-store"})
        await response.prepare(request)
        try:
            while True:
                lines = []
                while True:
                    line = await upstream.content.readline()
                    if not line:
                        return response
                    lines.append(line)
                    if not line.strip():
                        break
                fields = dict(line.decode().strip().split(":", 1) for line in lines if b":" in line)
                event = fields.get("event")
                if event:
                    value = json.loads(fields["data"])
                    self.frames.setdefault(chat, []).append((event, value))
                    if gate and connection == 1 and event == "update" and any(
                            item["role"] == "pending" for item in value.get("messages", [])):
                        gate.pending.set()
                        await gate.disconnect.wait()
                        # 在代理关闭真实响应，Chromium 的原生 EventSource 触发重连。
                        request.transport.close()
                        return response
                    if gate and connection == 2 and event == "snapshot":
                        gate.reconnected.set()
                        await gate.snapshot_release.wait()
                await response.write(b"".join(lines))
        except (ClientPayloadError, ConnectionError, asyncio.CancelledError):
            return response


async def wait(event):
    await asyncio.wait_for(event.wait(), 8)


async def api(session, url, path, data=None):
    method = "GET" if data is None else "POST"
    async with session.request(method, url + "/api/workbench" + path, json=data) as result:
        assert 200 <= result.status < 300, (method, path, result.status)
        raw = await result.read()
        return json.loads(raw) if raw else None


async def browser_page(browser, url, project, chat):
    context = await browser.new_context(viewport={"width": 1280, "height": 900})
    selection = json.dumps(json.dumps([project, chat]))
    await context.add_init_script("localStorage.setItem('delveforge.workbench.selection'," + selection + ")")
    page = await context.new_page()
    page.set_default_timeout(6000)
    await page.goto(url)
    await expect(page.locator("textarea#task")).to_be_visible()
    await expect(page.get_by_text("正在载入对话…")).to_have_count(0)
    return context, page


def dbrows(db, sql, *args):
    with contextlib.closing(sqlite3.connect(db.as_uri() + "?mode=ro", uri=True)) as con:
        return con.execute(sql, args).fetchall()


async def joint(browser, url, session, loop, db, order):
    project = (await api(session, url, "/projects", {"name": order}))["id"]
    async def conversation(title):
        return (await api(session, url, f"/projects/{project}/conversations", {"title": title}))["id"]
    owner, chat = await conversation("owner"), await conversation("subject")
    gate = loop.gate = Gate(chat)
    context, page = await browser_page(browser, url, project, chat)
    try:
        await page.locator(".skill-picker summary").click()
        buttons = page.locator(".skill-picker input")
        await expect(buttons).to_have_count(2)
        await buttons.nth(0).check()
        await page.locator(".skill-picker summary").click()
        await page.locator(".budget-menu summary").click()
        budget = page.locator(".budget-menu input")
        await budget.fill("21")
        await page.locator("#task").fill("T")
        entered, release = loop.waits[99] = asyncio.Event(), asyncio.Event()
        await api(session, url, f"/conversations/{owner}/messages", {"requestId": "owner", "text": "fixture-issue-99!"})
        await wait(entered)
        await page.locator(".send-btn").click()
        await wait(gate.ack_ready[0])
        await wait(gate.pending)
        await budget.fill("33")
        await page.locator(".skill-picker summary").click()
        await buttons.nth(0).uncheck()
        await buttons.nth(1).check()
        gate.disconnect.set()
        await wait(gate.reconnected)
        assert len(gate.posts) == 1
        await page.get_by_role("button", name="重试原消息").click()
        await wait(gate.ack_ready[1])
        original, ack, status = gate.posts[0]
        assert status == 202 and gate.posts[1][2] == 202
        assert original == gate.posts[1][0] and original["selectedSkillIds"] == ["user:a"]
        assert original["requestLimit"] == 21 and original["text"] == "T"
        key, mid = original["requestId"], ack["messageId"]
        assert (key, mid, ack["runId"]) == tuple(gate.posts[1][1][k] for k in ("requestId", "messageId", "runId"))
        if order == "ack-first":
            gate.ack_release[1].set()
            await expect(page.locator(".ack[role=status]")).to_contain_text("消息已保存")
        gate.snapshot_release.set()
        await expect(page.locator(".message.pending .skill-selection")).to_have_text("a · 用户")
        await page.locator(".message.pending").evaluate("element => { window.acceptedRow = element }")
        release.set()
        await expect(page.locator(".message.user .skill-selection")).to_have_text("a · 用户")
        await expect(page.locator(".state-chip")).to_have_text("已完成")
        assert await page.locator(".message.user").evaluate("element => element === window.acceptedRow")
        if order == "sse-first":
            gate.ack_release[1].set()
            await expect(page.locator(".ack[role=status]")).to_contain_text("消息已保存")
        gate.ack_release[0].set()
        # 两个原始 fetch 的响应体均已交给浏览器，随后等待 Vue 绘制。
        await page.wait_for_function("performance.getEntriesByType('resource').filter(e => e.name.endsWith('/messages')).length >= 2")
        await page.evaluate("() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))")
        assert len(gate.posts) == 2
        await expect(page.locator(".message.user")).to_have_count(1)
        await expect(page.locator(".message.pending")).to_have_count(0)
        await expect(page.locator("#task")).to_have_value("T")
        await expect(buttons.nth(1)).to_be_checked()
        await expect(buttons.nth(0)).not_to_be_checked()
        saved = await page.evaluate("(chat) => JSON.parse(sessionStorage.getItem('delveforge.workbench.submission.' + chat))", chat)
        assert saved["deliveries"] == [] and saved["draft"]["limit"] == 33 and saved["draft"]["skills"] == ["user:b"]
        rows = dbrows(db, """SELECT i.seq,i.record_seq,r.seq,i.acknowledged_run,r.run_id FROM input i JOIN record r
                           ON r.seq=i.record_seq WHERE i.conversation_id=? AND i.request_id=?""", chat, key)
        assert len(rows) == 1 and mid == "input:" + str(rows[0][0]) and rows[0][1] == rows[0][2]
        assert rows[0][3] == rows[0][4] == ack["runId"]
        assert dbrows(db, "SELECT count(*) FROM record WHERE conversation_id=? AND role='user'", chat) == [(1,)]
        assert dbrows(db, "SELECT count(*),sum(requests) FROM run WHERE conversation_id=?", chat) == [(1, 1)]
        seen = [m for _, f in loop.frames[chat] for m in f.get("messages", []) if m.get("requestId") == key]
        assert {m["role"] for m in seen} == {"pending", "user"}
        assert all(m["messageId"] == mid and m["selectedSkills"] == [{"id":"user:a","name":"a","scope":"user"}] for m in seen)
        await page.locator(".send-btn").click()
        await expect(page.locator(".message.user .skill-selection")).to_have_text(["a · 用户", "b · 用户"])
        assert gate.posts[2][0]["requestId"] != key and gate.posts[2][0]["selectedSkillIds"] == ["user:b"]
        await page.get_by_role("button", name="owner", exact=True).click()
        await expect(page.locator(".message.user")).to_contain_text("fixture-issue-99!")
        assert len(gate.posts) == 3
        print("PASS", order, "native reconnect, frozen retry, delayed original ACK, one input/record/run/row, D2 and new B ID", flush=True)
    finally:
        loop.gate = None
        gate.snapshot_release.set()
        gate.disconnect.set()
        for event in gate.ack_release:
            event.set()
        if 99 in loop.waits:
            loop.waits[99][1].set()
        await context.close()


async def tools_in_browser(browser, url, session, loop, db):
    project = (await api(session, url, "/projects", {"name": "tools"}))["id"]
    chat = (await api(session, url, f"/projects/{project}/conversations", {"title": "tools"}))["id"]
    context, page = await browser_page(browser, url, project, chat)
    for number, status in [(1, "SUCCEEDED"), (2, "FAILED"), (3, "FAILED")]:
        if number == 3:
            entered, release = loop.waits[number] = asyncio.Event(), asyncio.Event()
        await page.locator("#task").fill(f"fixture-issue-{number}!")
        await page.locator(".send-btn").click()
        if number == 3:
            await wait(entered)
            await page.get_by_role("button", name="停止任务", exact=True).click()
        await expect(page.locator(".tool-state").nth(number - 1)).to_have_text("已完成" if number == 1 else "操作失败")
        await expect(page.locator(".state-chip")).to_have_text("已停止" if number == 3 else "已完成")
        if number == 3:
            release.set()
        result = json.loads(dbrows(db, """SELECT i.result FROM invocation i JOIN run r ON r.id=i.run_id
                                WHERE r.conversation_id=? ORDER BY i.rowid DESC LIMIT 1""", chat)[0][0])
        assert result["operationStatus"] == status and "exit" not in result and SECRET not in json.dumps(result)
        assert loop.calls.count(number) == 1
        assert any(m.get("role") == "tool" and json.loads(m["text"]) == result
                   for _, frame in loop.frames[chat] for m in frame.get("messages", []))
    await page.locator("#task").fill("fixture-native-lookup!")
    await page.locator(".send-btn").click()
    await expect(page.locator(".tool-state").nth(3)).to_have_text("已完成")
    await expect(page.locator(".state-chip")).to_have_text("已完成")
    native = json.loads(dbrows(db, """SELECT i.result FROM invocation i JOIN run r ON r.id=i.run_id
                                   WHERE r.conversation_id=? AND i.name='Lookup'""", chat)[0][0])
    assert native["operationStatus"] == "SUCCEEDED" and "exit" not in native
    assert any(m.get("tool_name") == "Lookup" and json.loads(m["text"]) == native
               for _, frame in loop.frames[chat] for m in frame.get("messages", []))
    print("PASS native Java Lookup through real MVC, SQLite, SSE and Chromium", flush=True)
    assert all(loop.authorized) and SECRET not in json.dumps(loop.frames)
    print("PASS actual SDK over loopback: success, remote tool error, HTTP stop; matching generic receipts and scoped bearer", flush=True)
    # 保持活跃的 SSE 和一次已准入的阻塞请求，交给宿主的正常关闭路径。
    entered, _ = loop.waits[4] = asyncio.Event(), asyncio.Event()
    await page.locator("#task").fill("fixture-issue-4!")
    await page.locator(".send-btn").click()
    await wait(entered)
    return context


async def start_process(args, cwd, env, log):
    return await asyncio.create_subprocess_exec(*args, cwd=cwd, env=env, stdout=log, stderr=log)


async def stop_process(process):
    if process.returncode is not None:
        return
    process.terminate()
    try:
        await asyncio.wait_for(process.wait(), 12)
    except TimeoutError:
        process.kill()
        await process.wait()
        raise AssertionError("process did not terminate gracefully")


async def direct_vite(session, backend, env, log):
    # 此链路没有调序代理，直接验证真实开发代理能够及时送出快照和跨会话摘要。
    port = free_port()
    url = f"http://127.0.0.1:{port}"
    vite = await start_process(["node", "node_modules/vite/bin/vite.js", "--host", "127.0.0.1",
                                "--port", str(port), "--strictPort"], ROOT / "frontend",
                               {**env, "BACKEND_DEV_URL": backend}, log)
    try:
        for _ in range(120):
            if vite.returncode is not None:
                raise RuntimeError("direct Vite exited during startup")
            try:
                if (await api(session, url, "/health"))["status"] == "UP":
                    break
            except (OSError, AssertionError):
                pass
            await asyncio.sleep(.1)
        else:
            raise TimeoutError("direct Vite startup")
        project = (await api(session, url, "/projects", {"name": "direct"}))["id"]
        path = f"/projects/{project}/conversations"
        chat = (await api(session, url, path, {"title": "selected"}))["id"]
        async with session.get(url + f"/api/workbench/conversations/{chat}/events",
                               headers={"Accept": "text/event-stream"}) as stream:
            assert stream.status == 200 and stream.content_type == "text/event-stream"
            async def frame(kind):
                async with asyncio.timeout(6):
                    while True:
                        raw = await stream.content.readuntil(b"\n\n")
                        assert raw.endswith(b"\n\n"), "stream ended before " + kind
                        fields = dict(line.split(":", 1) for line in raw.decode().splitlines() if ":" in line)
                        if fields.get("event") == kind:
                            return json.loads(fields["data"])
            snapshot = await frame("snapshot")
            assert snapshot["messages"] == [] and [c["id"] for c in snapshot["conversations"]] == [chat]
            other = (await api(session, url, path, {"title": "neighbour"}))["id"]
            delta = await frame("update")
            assert {c["id"] for c in delta["conversations"]} == {chat, other} and "messages" not in delta
        print("PASS direct Linux Vite to Java SSE snapshot and scoped navigation delta", flush=True)
    finally:
        await stop_process(vite)


async def main(chromium):
    report = next(ROOT.glob("backend/delveforge-app/target/surefire-reports/TEST-*.xml"))
    props = ElementTree.parse(report).getroot().find("properties")
    classpath = next(p.get("value") for p in props if p.get("name") == "java.class.path")
    backend, ui = free_port(), free_port()
    while backend == ui:
        ui = free_port()
    origin = f"http://127.0.0.1:{ui}"
    with tempfile.TemporaryDirectory(prefix="delveforge-integrated-") as root, contextlib.ExitStack() as files:
        workbench = Path(root) / "workbench"
        for name in ("a", "b"):
            path = workbench / "user/skills" / name / "SKILL.md"
            path.parent.mkdir(parents=True)
            path.write_text(f"---\nname: {name}\ndescription: browser fixture\n---\nprivate skill {name}", encoding="utf-8")
        db = workbench / "control.db"
        async with ClientSession() as session:
            loop = Loopback(f"http://127.0.0.1:{backend}", session)
            server = web.Application()
            server.router.add_post("/fixture/mcp", loop.mcp)
            server.router.add_route("*", "/api/{tail:.*}", loop.proxy)
            runner = web.AppRunner(server, shutdown_timeout=1)
            await runner.setup()
            site = web.TCPSite(runner, "127.0.0.1", 0)
            await site.start()
            port = runner.addresses[0][1]
            java_log = files.enter_context((Path(root) / "java.log").open("w+b"))
            vite_log = files.enter_context((Path(root) / "vite.log").open("w+b"))
            env = {"PATH": os.environ["PATH"], "LANG": "C.UTF-8"}
            java = await start_process(["java", "-cp", classpath,
                "com.ayywl.delveforge.infrastructure.workbench.BrowserIntegrationFixture", f"--fixture.port={port}",
                f"--server.port={backend}", f"--delveforge.workbench.ui-port={ui}",
                f"--delveforge.workbench.directory={workbench}", "--logging.file.name=",
                "--logging.level.io.modelcontextprotocol=OFF"], ROOT, env, java_log)
            vite = await start_process(["node", "node_modules/vite/bin/vite.js", "--host", "127.0.0.1",
                "--port", str(ui), "--strictPort"], ROOT / "frontend",
                {**env, "BACKEND_DEV_URL": f"http://127.0.0.1:{port}"}, vite_log)
            try:
                for _ in range(150):
                    if java.returncode is not None or vite.returncode is not None:
                        raise RuntimeError("fixture exited during startup")
                    try:
                        if (await api(session, loop.backend, "/health"))["status"] == "UP":
                            break
                    except (OSError, AssertionError):
                        pass
                    await asyncio.sleep(.1)
                else:
                    raise TimeoutError("fixture startup")
                versions = dbrows(db, "SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank")
                assert [v for (v,) in versions] == [str(v) for v in range(1, 13)]
                await direct_vite(session, loop.backend, env, vite_log)
                async with async_playwright() as browser_driver:
                    browser = await browser_driver.chromium.launch(executable_path=chromium, headless=True)
                    try:
                        for order in ("ack-first", "sse-first"):
                            await joint(browser, origin, session, loop, db, order)
                        await tools_in_browser(browser, origin, session, loop, db)
                        before = time.monotonic()
                        loop.stopping = True
                        await stop_process(java)
                        shutdown_time = time.monotonic() - before
                        assert loop.calls.count(4) == 1
                        assert dbrows(db, "PRAGMA integrity_check") == [("ok",)]
                        assert not dbrows(db, "PRAGMA foreign_key_check")
                        fileset = list(db.parent.glob("control.db*"))
                        stamped = [(p, p.stat().st_mtime_ns) for p in fileset]
                        await asyncio.sleep(.2)
                        assert all(p.stat().st_mtime_ns == stamp for p, stamp in stamped)
                        print("PASS shutdown during live stream and MCP call, Java exited in %.2fs, DB intact" %
                              shutdown_time, flush=True)
                    finally:
                        await browser.close()
                java_log.seek(0)
                assert SECRET.encode() not in java_log.read()
            finally:
                for _, release in loop.waits.values():
                    release.set()
                await stop_process(vite)
                await stop_process(java)
                await runner.cleanup()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium", default=shutil.which("chromium"))
    asyncio.run(main(parser.parse_args().chromium))
