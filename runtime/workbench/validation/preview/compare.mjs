import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { basename, dirname, join, resolve } from 'node:path'
import { setValue, startApp } from './app.mjs'
import { openBrowser, until } from './browser.mjs'
import { httpCases, request, routeAfterChange, stream } from './http.mjs'
import { checkDesktop, makeTopology } from './topology.mjs'

const mode = process.argv[2] || '--docker'
assert.ok(['--docker', '--config', '--direct'].includes(mode), 'Expected --docker, --config or --direct')

async function directHmr(port, root) {
    const get = path => request(port, 'localhost', path)
    const source = (await get('/@vite/client')).body.toString()
    const token = /const wsToken = "([^"]+)"/.exec(source)?.[1]
    assert.ok(token, 'Vite client must carry its fixture WebSocket token')
    await get('/app.js')
    await get('/value.js')
    const socket = new WebSocket(`ws://127.0.0.1:${port}/?token=${encodeURIComponent(token)}`, 'vite-hmr')
    const frames = []
    socket.onmessage = event => frames.push(JSON.parse(event.data))
    try {
        await until(() => frames.some(frame => frame.type === 'connected'), 'Vite handshake')
        const nonce = crypto.randomUUID()
        socket.send(JSON.stringify({ type: 'custom', event: 'fixture:ping', data: nonce }))
        await until(() => frames.some(frame => frame.event === 'fixture:pong' && frame.data === nonce), 'Vite echo')
        await setValue(root, 'wire-change')
        await until(() => frames.some(frame => frame.type === 'update'
            && frame.updates.some(update => update.acceptedPath === '/value.js')), 'Vite hot update')
        assert.match((await get('/value.js')).body.toString(), /wire-change/)
    } finally {
        socket.close()
        await setValue(root, 'A1')
    }
}

async function direct(dir, check) {
    const vite = await import('../../../../frontend/node_modules/vite/dist/node/index.js')
    const app = await startApp(vite, join(dir, 'A1'), 'A1', '127.0.0.1', 0)
    const port = app.httpServer.address().port
    try {
        await check('HTTP, HEAD, 1 MiB attachment, 206 and 416', () => httpCases(port, 'localhost', 'A1'))
        await check('live HTTP stream', async () => {
            const live = await stream(port, 'localhost', 'A1')
            try {
                const initial = live.state.bytes
                await until(() => live.state.bytes > initial, 'next stream event')
            } finally { live.close() }
        })
        await check('Node WebSocket echo and Vite hot-update frame', () => directHmr(port, join(dir, 'A1')))
        await check('Chromium 101, bidirectional WebSocket and Vite HMR', async () => {
            const browser = await openBrowser(join(dir, 'browser'))
            try {
                const page = await browser.tab('http://localhost:' + port, 'A1')
                await page.ping()
                await setValue(join(dir, 'A1'), 'changed')
                await page.value('changed')
                await page.ping()
            } finally { await browser.close() }
        })
    } finally { await app.close() }
}

async function candidate(kind, dir, check, evidence) {
    const topology = await makeTopology(kind, dir, evidence)
    const host = () => 'p-' + randomBytes(12).toString('hex') + '.localhost'
    const a1 = host(), a2 = host(), b1 = host()
    const first = { [a1]: 'dev:5173' }
    const both = { ...first, [a2]: 'dev:5174' }
    await topology.snapshot('a', first)
    await topology.snapshot('b', { [b1]: 'dev:5173' })
    await check('Compose configuration', () => topology.validate(), true)
    if (mode === '--config') return

    const streams = []
    let browser
    try {
        topology.start()
        topology.versions()
        const { a, b } = topology.ports()
        for (const [port, host, id] of [[a, a1, 'A1'], [b, b1, 'B1']]) {
            await until(async () => {
                const reply = await request(port, host, '/identity').catch(() => null)
                return reply?.body.toString() === id
            }, id + ' startup', 30000)
        }
        assert.equal((await request(a, a2, '/identity')).status, 404)
        await topology.snapshot('a', both, true)
        await until(async () => (await routeAfterChange(a, a2))?.body.toString() === 'A2', 'second A route')
        for (const [port, host, id] of [[a, a1, 'A1'], [a, a2, 'A2'], [b, b1, 'B1']]) {
            await check(id + ' HTTP, HEAD, attachment, 206 and 416', () => httpCases(port, host, id))
        }
        await check('unknown/cross-project hosts and private management', async () => {
            for (const [port, wrong] of [[a, b1], [b, a1], [b, a2], [a, host()]]) {
                assert.equal((await request(port, wrong, '/identity')).status, 404)
            }
            for (const path of ['/config/', '/load', '/routes', '/lookup/history', '/api/workbench/projects']) {
                const result = await request(a, a1, path)
                assert.equal(result.status, 404)
                assert.equal(result.body.toString(), 'fixture app A1')
            }
            topology.checkPrivate('a')
            topology.checkPrivate('b')
        })

        let pageA1, pageA2, pageB1
        await check('three browser WebSockets and Vite HMR', async () => {
            browser = await openBrowser(join(dir, 'browser'))
            pageA1 = await browser.tab(`http://${a1}:${a}`, 'A1')
            pageA2 = await browser.tab(`http://${a2}:${a}`, 'A2')
            pageB1 = await browser.tab(`http://${b1}:${b}`, 'B1')
            await Promise.all([pageA1.ping(), pageA2.ping(), pageB1.ping()])
            topology.updateA()
            await pageA1.value('changed')
            await Promise.all([pageA1.ping(), pageA2.value('A2'), pageB1.value('B1')])
        })
        for (const [port, host, id] of [[a, a1, 'A1'], [a, a2, 'A2'], [b, b1, 'B1']]) {
            streams.push(await stream(port, host, id))
        }
        await topology.snapshot('a', first, true)
        await check('revoked host refuses new requests', async () => {
            await until(async () => (await routeAfterChange(a, a2))?.status === 404, 'route removal')
        })
        await check('revoked route closes existing HTTP stream', () => until(() => streams[1].state.closed, 'A2 EOF'))
        await check('other routes keep existing HTTP streams', async () => {
            for (const live of [streams[0], streams[2]]) {
                const initial = live.state.bytes
                await until(() => live.state.bytes > initial && !live.state.closed, 'continuing HTTP stream')
            }
        })
        await check('revoked route closes original browser WebSocket', async () => {
            assert.ok(pageA2, 'A2 browser session unavailable')
            await until(pageA2.disconnected, 'A2 original WebSocket close')
        })
        await check('other routes keep original browser WebSockets', async () => {
            assert.ok(pageA1 && pageB1, 'A1/B1 browser session unavailable')
            await Promise.all([pageA1.ping(), pageB1.ping()])
        })
        topology.stopGatewayA()
        await check('gateway A offline, project B available', async () => {
            const reply = await request(a, a1, '/identity').catch(error => {
                if (['ECONNRESET', 'ECONNREFUSED'].includes(error.code)) return null
                throw error
            })
            assert.ok(reply === null || [502, 503, 504].includes(reply.status))
            assert.equal((await request(b, b1, '/identity')).body.toString(), 'B1')
        })
        topology.startGatewayA()
        const restarted = topology.ports()
        await check('gateway restart preserves Windows URL', () => assert.equal(restarted.a, a))
        await check('gateway restart honors current route snapshot', async () => {
            await until(async () => {
                const reply = await request(restarted.a, a1, '/identity').catch(() => null)
                return reply?.body.toString() === 'A1'
            }, 'A1 after restart')
            for (const missing of [a2, b1, host()]) {
                assert.equal((await request(restarted.a, missing, '/identity')).status, 404)
            }
            assert.equal((await request(b, b1, '/identity')).body.toString(), 'B1')
        })
        topology.offlineA()
        await check('upstream loss fails A and preserves B', async () => {
            assert.ok([502, 503, 504].includes((await request(restarted.a, a1, '/identity')).status))
            assert.equal((await request(b, b1, '/identity')).body.toString(), 'B1')
        })
    } finally {
        for (const live of streams) live.close()
        try { if (browser) await browser.close() }
        finally {
            try { await topology.collect() }
            finally { topology.stop() }
        }
    }
}

let failed = false
const evidenceParent = process.env.DF_PREVIEW_EVIDENCE || (mode === '--docker' ? tmpdir() : undefined)
let evidenceRoot
if (evidenceParent) {
    await mkdir(evidenceParent, { recursive: true })
    evidenceRoot = await mkdtemp(join(resolve(evidenceParent), 'df-preview-evidence-'))
    console.log('Evidence', evidenceRoot)
}
let candidates = mode === '--direct' ? ['direct'] : ['go', 'caddy']
if (mode === '--docker') {
    try {
        await checkDesktop(evidenceRoot)
    } catch (error) {
        const reason = error.dockerStderr || error.message
        console.error('Docker Desktop preflight failed.', reason)
        await writeFile(join(evidenceRoot, 'preflight.json'), JSON.stringify({
            passed: false, reason, dockerExit: error.status ?? null, code: error.code ?? null,
        }, null, 2))
        process.exitCode = error.status > 0 ? error.status : 1
        candidates = []
    }
}
for (const kind of candidates) {
    const parent = resolve(tmpdir())
    const dir = await mkdtemp(join(parent, 'df-preview-'))
    const evidence = evidenceRoot && join(evidenceRoot, kind)
    if (evidence) await mkdir(evidence)
    const checks = []
    async function check(name, action, required = false) {
        try {
            await action()
            console.log('PASS', kind, name)
            checks.push({ name, passed: true })
        } catch (error) {
            failed = true
            console.error('FAIL', kind, name, error.message)
            checks.push({ name, passed: false, error: error.message })
            if (required) throw error
        }
    }
    try {
        if (kind === 'direct') await direct(dir, check)
        else await candidate(kind, dir, check, evidence)
    } catch (error) {
        console.error('FAIL', kind, error.message)
        checks.push({ name: 'candidate execution', passed: false, error: error.message })
        failed = true
    } finally {
        try {
            assert.equal(dirname(resolve(dir)), parent)
            assert.ok(basename(dir).startsWith('df-preview-'))
            await rm(dir, { recursive: true, force: true, maxRetries: 4, retryDelay: 200 })
        } catch (error) {
            failed = true
            console.error('FAIL', kind, 'temporary directory cleanup', error.message)
            checks.push({ name: 'temporary directory cleanup', passed: false, error: error.message })
        }
        if (evidence) await writeFile(join(evidence, 'checks.json'), JSON.stringify(checks, null, 2))
    }
}
if (failed) process.exitCode = 1
