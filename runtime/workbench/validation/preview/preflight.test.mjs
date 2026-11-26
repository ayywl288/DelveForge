import assert from 'node:assert/strict'
import childProcess from 'node:child_process'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { syncBuiltinESMExports } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import timers from 'node:timers/promises'
import { checkDesktop } from './topology.mjs'

const endpoint = 'npipe:////./pipe/dockerDesktopLinuxEngine'
const missing = 'failed to connect to the docker API at ' + endpoint
    + '; check if the path is correct and if the daemon is running: open //./pipe/dockerDesktopLinuxEngine: '
    + 'The system cannot find the file specified.\n'
const denied = 'permission denied while trying to connect to the docker API at ' + endpoint + '\n'
const desktop = (name, fn) => test(name, { skip: process.platform !== 'win32' }, fn)

async function engine(t, answer) {
    const dir = await mkdtemp(join(tmpdir(), 'df-preflight-test-'))
    const spawn = childProcess.execFileSync
    const calls = []
    const waits = []
    let clock = Date.now()
    const originalHost = process.env.DOCKER_HOST
    const originalContext = process.env.DOCKER_CONTEXT
    process.env.DOCKER_HOST = endpoint
    delete process.env.DOCKER_CONTEXT
    t.after(async () => {
        t.mock.restoreAll()
        syncBuiltinESMExports()
        if (originalHost === undefined) delete process.env.DOCKER_HOST
        else process.env.DOCKER_HOST = originalHost
        if (originalContext === undefined) delete process.env.DOCKER_CONTEXT
        else process.env.DOCKER_CONTEXT = originalContext
        await rm(dir, { recursive: true })
    })
    // 子进程通过实际文件描述符输出及退出；测试进程不连接 Docker。
    t.mock.method(childProcess, 'execFileSync', (command, args, options) => {
        assert.equal(command, 'docker')
        calls.push(args)
        const result = answer(args, calls.length)
        return spawn(process.execPath, ['-e',
            'const r = JSON.parse(process.argv[1]); process.stdout.write(r.out || ""); '
            + 'process.stderr.write(r.err || ""); process.exitCode = r.status || 0', JSON.stringify(result),
        ], options)
    })
    t.mock.method(Date, 'now', () => clock)
    t.mock.method(timers, 'setTimeout', async ms => { waits.push(ms); clock += ms })
    syncBuiltinESMExports()
    return { dir, calls, waits, run: () => checkDesktop(dir) }
}

desktop('missing Desktop pipe can recover, with raw stderr and probe statuses retained', async t => {
    const probe = await engine(t, (_, n) => n === 1 ? { err: missing, status: 1 } : { out: 'linux\n' })
    await probe.run()
    assert.equal(probe.calls.length, 2)
    assert.deepEqual(probe.waits, [5000])
    assert.equal(await readFile(join(probe.dir, 'docker-stderr.log'), 'utf8'), missing)
    assert.match(await readFile(join(probe.dir, 'docker-commands.log'), 'utf8'), /info \(exit 1\)[\s\S]*info \(exit 0\)/)
})

desktop('a persistently missing pipe stops at the startup deadline', async t => {
    const probe = await engine(t, () => ({ err: missing, status: 1 }))
    await assert.rejects(probe.run(), /within 60 seconds/)
    assert.equal(probe.waits.reduce((sum, ms) => sum + ms, 0), 60000)
    assert.equal(probe.calls.length, 12)
})

for (const [name, message, status] of [
    ['access denied', denied, 1],
    ['ordinary Docker error', 'configuration failed\n', 23],
    ['missing unrelated file', 'open config.json: The system cannot find the file specified.\n', 1],
    ['missing unrelated pipe', missing.replaceAll('dockerDesktopLinuxEngine', 'unrelated'), 1],
]) {
    desktop(name + ' exits immediately', async t => {
        const probe = await engine(t, () => ({ err: message, status }))
        await assert.rejects(probe.run(), error => error.status === status && error.dockerStderr === message.trim())
        assert.equal(probe.calls.length, 1)
        assert.deepEqual(probe.waits, [])
    })
}

desktop('non-Linux daemon is rejected immediately', async t => {
    const probe = await engine(t, () => ({ out: 'windows\n' }))
    await assert.rejects(probe.run(), /Linux containers/)
    assert.equal(probe.calls.length, 1)
    assert.deepEqual(probe.waits, [])
})

desktop('an explicit remote context takes priority over DOCKER_HOST and is rejected before docker info', async t => {
    const probe = await engine(t, () => ({ out: 'tcp://example.invalid:2376\n' }))
    process.env.DOCKER_CONTEXT = 'fixture-remote'
    await assert.rejects(probe.run(), /local Windows Docker Desktop named pipe/)
    assert.deepEqual(probe.calls, [['context', 'inspect', '--format', '{{.Endpoints.docker.Host}}', 'fixture-remote']])
    assert.deepEqual(probe.waits, [])
})
