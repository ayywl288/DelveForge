// JVM 验收负责准入、登记、撤销和恢复。这里的 Windows 客户端只接收原生 Preview 回执 URL。
import assert from 'node:assert/strict'
import { basename, join } from 'node:path'
import { createInterface } from 'node:readline'
import { openBrowser, until } from './browser.mjs'
import { httpCases, request, stream } from './http.mjs'

const [profile, ...addresses] = process.argv.slice(2)
assert.equal(process.platform, 'win32')
assert.equal(addresses.length, 3)
const [a1, a2, b1] = addresses.map(value => {
    assert.match(value, /^http:\/\/p-[a-f0-9]{24}\.localhost:[1-9]\d{0,4}\/?$/)
    return new URL(value)
})
assert.equal(a1.port, a2.port)
assert.notEqual(a1.port, b1.port)
assert.equal(new Set([a1.hostname, a2.hostname, b1.hostname]).size, 3)

process.env.PREVIEW_BROWSER ||= join(process.env.ProgramFiles, 'Google/Chrome/Application/chrome.exe')
assert.equal(basename(process.env.PREVIEW_BROWSER).toLowerCase(), 'chrome.exe')
const browser = await openBrowser(profile)
const input = createInterface({ input: process.stdin })
const commands = input[Symbol.asyncIterator]()
const streams = []

async function phase(name) {
    console.log('READY ' + name)
    const command = await commands.next()
    assert.equal(command.value, name, 'JUnit must complete ' + name)
}

try {
    const { product } = await browser.version()
    assert.match(product, /^Chrome\//)
    console.log('Browser ' + product)
    for (const [url, id] of [[a1, 'A1'], [a2, 'A2'], [b1, 'B1']]) {
        await httpCases(Number(url.port), url.hostname, id)
        streams.push(await stream(Number(url.port), url.hostname, id))
    }
    for (const [published, wrongHost] of [[a1, b1], [b1, a1], [b1, a2]]) {
        assert.equal((await request(Number(published.port), wrongHost.hostname, '/identity')).status, 404)
    }
    console.log('PASS three routes, HEAD, 1 MiB attachment, 206/416, private project host selection')
    const pages = []
    for (const [url, id] of [[a1, 'A1'], [a2, 'A2'], [b1, 'B1']]) {
        pages.push(await browser.tab(url.href, id))
    }
    await Promise.all(pages.map(page => page.ping()))
    await phase('update')
    await pages[0].value('changed')
    await Promise.all([pages[0].ping(), pages[1].value('A2'), pages[2].value('B1')])
    console.log('PASS original Chrome WebSockets, bidirectional frames and Vite DOM hot update')
    await phase('revoke')
    assert.equal((await request(Number(a2.port), a2.hostname, '/identity')).status, 404)
    await until(() => streams[1].state.closed && pages[1].disconnected(), 'revoked HTTP stream and original WebSocket')
    for (const i of [0, 2]) {
        const previous = streams[i].state.bytes
        await until(() => !streams[i].state.closed && streams[i].state.bytes > previous, 'unrelated HTTP stream')
        await pages[i].ping()
    }
    console.log('PASS revoked route closes both original connections; both unaffected routes retain theirs')
    await phase('recreate')
    await httpCases(Number(a1.port), a1.hostname, 'A1')
    assert.equal((await request(Number(a2.port), a2.hostname, '/identity')).status, 404)
    await (await browser.tab(a1.href, 'A1', 'changed')).ping()
    await pages[2].ping()
    console.log('PASS original full URL in Chrome after proxy removal and recreation; other project stayed online')
} finally {
    input.close()
    for (const live of streams) live.close()
    await browser.close()
}
