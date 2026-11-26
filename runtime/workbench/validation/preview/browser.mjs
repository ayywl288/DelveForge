import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { existsSync } from 'node:fs'
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

export async function until(read, description, timeout = 12000) {
    const end = Date.now() + timeout
    while (Date.now() < end) {
        const value = await read()
        if (value) return value
        await delay(100)
    }
    throw new Error('Timed out waiting for ' + description)
}

async function devTools(url, onEvent = () => {}) {
    const socket = new WebSocket(url)
    await new Promise((resolve, reject) => {
        socket.addEventListener('open', resolve, { once: true })
        socket.addEventListener('error', () => reject(new Error('Browser debugger connection failed')), { once: true })
    })
    const pending = new Map()
    let sequence = 0
    socket.onmessage = ({ data }) => {
        const message = JSON.parse(data)
        if (!message.id) return onEvent(message.method, message.params)
        const handler = pending.get(message.id)
        if (handler) {
            pending.delete(message.id)
            if (message.error) handler.reject(new Error(message.error.message))
            else handler.resolve(message.result)
        }
    }
    socket.onclose = () => {
        for (const handler of pending.values()) handler.reject(new Error('Browser debugger disconnected'))
        pending.clear()
    }
    return {
        call(method, params = {}) {
            const id = ++sequence
            return new Promise((resolve, reject) => {
                const timer = setTimeout(() => {
                    pending.delete(id)
                    reject(new Error(method + ' timed out'))
                }, 8000)
                pending.set(id, {
                    resolve(result) { clearTimeout(timer); resolve(result) },
                    reject(error) { clearTimeout(timer); reject(error) },
                })
                socket.send(JSON.stringify({ id, method, params }))
            })
        },
        close() { socket.close() },
    }
}

export async function waitForBrowserEndpoint(profile, proc) {
    let launchError
    const onError = error => { launchError = error }
    proc.once('error', onError)
    try {
        return await until(async () => {
            if (launchError) throw launchError
            if (proc.signalCode) throw new Error('Browser exited with signal ' + proc.signalCode)
            // Windows 启动器可把独立配置目录交给子进程，再以 0 正常退出。
            if (proc.exitCode !== null && proc.exitCode !== 0) {
                throw new Error('Browser exited with code ' + proc.exitCode)
            }
            const path = join(profile, 'DevToolsActivePort')
            const content = await readFile(path, 'utf8').catch(error => {
                if (error.code === 'ENOENT' || error.code === 'EBUSY') return ''
                throw error
            })
            const lines = content.trim().split(/\r?\n/)
            return lines.length === 2 && lines
        }, 'browser startup')
    } finally {
        proc.off('error', onError)
    }
}

export async function openBrowser(profile) {
    const executable = [
        process.env.PREVIEW_BROWSER,
        join(process.env['ProgramFiles(x86)'] || '', 'Microsoft/Edge/Application/msedge.exe'),
        join(process.env.ProgramFiles || '', 'Google/Chrome/Application/chrome.exe'),
    ].find(path => path && existsSync(path))
    assert.ok(executable, 'Set PREVIEW_BROWSER to a Chromium executable')
    const proc = spawn(executable, [
        '--headless=new', '--no-first-run', '--no-default-browser-check', '--disable-extensions',
        '--disable-background-networking', '--disable-sync', '--no-proxy-server', '--remote-debugging-port=0',
        '--remote-debugging-address=127.0.0.1', '--user-data-dir=' + profile, 'about:blank',
    ], { stdio: ['ignore', 'ignore', 'inherit'], windowsHide: true })
    const closed = new Promise(resolve => proc.once('close', resolve))
    let control
    const tabs = []
    async function close() {
        for (const tab of tabs) tab.close()
        if (control) {
            await control.call('Browser.close').catch(() => {})
            control.close()
        }
        if (proc.exitCode === null && !proc.signalCode) proc.kill()
        await Promise.race([closed, delay(2000)])
    }
    try {
        const lines = await waitForBrowserEndpoint(profile, proc)
        const origin = '127.0.0.1:' + lines[0]
        control = await devTools('ws://' + origin + lines[1])
        return {
            close,
            version: () => control.call('Browser.getVersion'),
            async tab(url, id, initialValue = id) {
                const response = await fetch('http://' + origin + '/json/new?about:blank', { method: 'PUT' })
                assert.equal(response.status, 200)
                const details = await response.json()
                const sockets = new Map()
                const closedIds = new Set()
                const tab = await devTools(details.webSocketDebuggerUrl, (method, params) => {
                    if (method === 'Network.webSocketCreated') sockets.set(params.requestId, { url: params.url })
                    if (method === 'Network.webSocketHandshakeResponseReceived') {
                        const socket = sockets.get(params.requestId)
                        if (socket) socket.status = params.response.status
                    }
                    if (method === 'Network.webSocketClosed') closedIds.add(params.requestId)
                })
                tabs.push(tab)
                await tab.call('Network.enable')
                await tab.call('Page.enable')
                await tab.call('Page.navigate', { url })
                const originalId = await until(() => [...sockets].find(([, socket]) =>
                    socket.status === 101 && new URL(socket.url).host === new URL(url).host
                )?.[0], id + ' WebSocket 101 on preview origin')
                async function evaluate(expression) {
                    const answer = await tab.call('Runtime.evaluate', { expression, returnByValue: true })
                    if (answer.exceptionDetails) throw new Error('Browser expression failed')
                    return answer.result.value
                }
                async function value(expected) {
                    await until(async () => (await evaluate("document.querySelector('#value')?.textContent"))
                        === expected, id + ' DOM value ' + expected)
                }
                await value(initialValue)
                return {
                    value,
                    disconnected: () => closedIds.has(originalId),
                    async ping() {
                        const token = crypto.randomUUID()
                        await evaluate('window.fixturePing(' + JSON.stringify(token) + ')')
                        await until(async () => (await evaluate('window.fixturePong')) === token, id + ' socket echo')
                        assert.ok(!closedIds.has(originalId), id + ' original WebSocket closed')
                    },
                }
            },
        }
    } catch (error) {
        await close()
        throw error
    }
}
