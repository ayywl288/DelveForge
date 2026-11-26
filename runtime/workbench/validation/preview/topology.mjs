import assert from 'node:assert/strict'
import { createHash, randomInt } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { appendFileSync, closeSync, fstatSync, openSync, readFileSync, unlinkSync } from 'node:fs'
import { copyFile, mkdir, rename, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const context = fileURLToPath(new URL('./', import.meta.url))
const labels = { 'dev.delveforge.validation': 'preview-comparison' }
const bridgeMode = 'com.docker.network.bridge.gateway_mode_ipv4'

function docker(args, evidence, { timeout = 600_000, preflight = false } = {}) {
    const capture = join(tmpdir(), 'df-preview-' + crypto.randomUUID() + '.log')
    const descriptor = openSync(capture, 'wx')
    const errorLog = evidence ? openSync(join(evidence, 'docker-stderr.log'), 'a') : undefined
    const errorOffset = errorLog === undefined ? 0 : fstatSync(errorLog).size
    let outcome = 'exit 0'
    try {
        execFileSync('docker', args, {
            windowsHide: true, stdio: ['ignore', descriptor, errorLog ?? 'inherit'], timeout,
        })
        return readFileSync(capture, 'utf8').trim()
    } catch (error) {
        outcome = error.status == null ? (error.code || error.signal || 'unknown') : 'exit ' + error.status
        if (evidence) {
            const rawError = readFileSync(join(evidence, 'docker-stderr.log')).subarray(errorOffset)
            error.dockerStderr = rawError.toString('utf8').trim()
            if (!preflight) process.stderr.write(rawError)
        }
        throw error
    } finally {
        closeSync(descriptor)
        if (errorLog !== undefined) closeSync(errorLog)
        try {
            if (evidence) {
                const label = args[0] === 'compose' ? 'compose ' + args[5] : args[0]
                appendFileSync(join(evidence, 'docker-commands.log'),
                    '\n' + new Date().toISOString() + ' docker ' + label + ' (' + outcome + ')\n'
                    + readFileSync(capture, 'utf8'))
            }
        } finally { unlinkSync(capture) }
    }
}

export async function checkDesktop(evidence) {
    if (process.platform !== 'win32') throw new Error('Run the comparison on Windows Docker Desktop.')
    const preflight = { preflight: true, timeout: 5000 }
    const context = process.env.DOCKER_CONTEXT
    const endpoint = (!context && process.env.DOCKER_HOST)
        || docker(['context', 'inspect', '--format', '{{.Endpoints.docker.Host}}', ...(context ? [context] : [])],
            evidence, preflight)
    const pipe = /^npipe:\/\/\/\/\.\/pipe\/(dockerDesktopLinuxEngine|docker_engine)$/i.exec(endpoint)?.[1]
    if (!pipe) throw new Error('The active Docker endpoint must use a local Windows Docker Desktop named pipe.')
    const missingPipe = 'failed to connect to the docker API at ' + endpoint
        + '; check if the path is correct and if the daemon is running: open //./pipe/' + pipe
        + ': The system cannot find the file specified.'

    // 只等待已选管道在 Windows 重启后出现；权限、配置和其他引擎错误立即返回。
    const deadline = Date.now() + 60_000
    let waiting = false
    while (Date.now() < deadline) {
        try {
            const remaining = Math.max(1, deadline - Date.now())
            const system = docker(['info', '--format', '{{.OSType}}'], evidence,
                { ...preflight, timeout: Math.min(preflight.timeout, remaining) })
            if (system !== 'linux') throw new Error('Switch Docker Desktop to Linux containers before running the comparison.')
            return
        } catch (error) {
            if (error.status !== 1 || error.dockerStderr !== missingPipe) throw error
            if (!waiting) console.log('Waiting up to 60 seconds for Docker Desktop to create its Linux engine pipe.')
            waiting = true
            const remaining = deadline - Date.now()
            if (remaining > 0) await delay(Math.min(5000, remaining))
        }
    }
    throw new Error('Docker Desktop did not create the selected engine pipe within 60 seconds. '
        + 'Start Docker Desktop, wait for the Linux engine to be ready, then rerun the comparison.')
}

function caddyConfig(routes) {
    const hosts = Object.entries(routes).map(([host, dial]) => ({
        match: [{ host: [host] }],
        handle: [{ handler: 'reverse_proxy', upstreams: [{ dial }] }],
        terminal: true,
    }))
    hosts.push({ handle: [{ handler: 'static_response', status_code: 404 }] })
    return {
        admin: { listen: 'unix//tmp/preview-admin.sock' },
        apps: { http: { servers: { preview: {
            listen: ['preview-ingress:8080'],
            automatic_https: { disable: true },
            routes: hosts,
        } } } },
    }
}

export async function makeTopology(kind, dir, evidence) {
    const name = 'dfpreview' + crypto.randomUUID().replaceAll('-', '')
    const file = join(dir, 'compose.json')
    const configDir = project => join(dir, project)
    const fileName = kind === 'caddy' ? 'caddy.json' : 'routes.json'
    const run = args => docker(args, evidence)
    const compose = (...args) => run(['compose', '-p', name, '-f', file, ...args])
    const services = {}
    const networks = {}
    const slot = randomInt(32768)
    const prefix = `10.${224 + (slot >> 11)}.${(slot >> 3) & 255}.`
    for (const project of ['a', 'b']) {
        const inner = 'inner-' + project
        const edge = 'edge-' + project
        networks[inner] = { driver: 'bridge', internal: true, driver_opts: { [bridgeMode]: 'isolated' }, labels }
        networks[edge] = { driver: 'bridge', labels }
        const base = (slot % 8) * 32 + (project === 'a' ? 0 : 16)
        const devIP = prefix + (base + 2)
        const appNetwork = { aliases: ['dev'] }
        if (kind === 'go') {
            networks[inner].ipam = { config: [{ subnet: prefix + base + '/28', ip_range: prefix + (base + 8) + '/29' }] }
            appNetwork.ipv4_address = devIP
        }
        services['app-' + project] = {
            build: { context, dockerfile: 'App.Dockerfile' },
            command: project === 'a' ? ['A1', 'A2'] : ['B1'],
            networks: { [inner]: appNetwork },
            labels,
        }
        const gateway = kind === 'caddy'
            ? { image: 'caddy:2.10.2-alpine', entrypoint: ['caddy', 'run', '--config', '/routes/caddy.json'] }
            : { build: { context: join(context, '../../gateway') }, environment: { DF_PREVIEW_DEV_IP: devIP },
                tmpfs: ['/run/preview:rw,noexec,nosuid,nodev,mode=0700,uid=65534,gid=65534'] }
        services['gateway-' + project] = {
            ...gateway,
            ports: [{ target: 8080, host_ip: '127.0.0.1', protocol: 'tcp' }],
            volumes: [{ type: 'bind', source: configDir(project), target: '/routes', read_only: true }],
            // 入口别名仅在外侧网桥可解析；宿主发布端口也经此外侧接口到达。
            networks: { [edge]: { aliases: ['preview-ingress'], gw_priority: 1 }, [inner]: {} },
            sysctls: { 'net.ipv4.ip_forward': '0' },
            labels,
        }
        await mkdir(configDir(project))
    }
    await writeFile(file, JSON.stringify({ services, networks }, null, 2))
    if (evidence) {
        await copyFile(file, join(evidence, 'compose.json'))
        await writeFile(join(evidence, 'project.txt'), name + '\n')
    }
    let revision = 0

    async function snapshot(project, routes, reload = false) {
        for (const [host, dial] of Object.entries(routes)) {
            assert.match(host, /^p-[a-f0-9]{24}\.localhost$/)
            assert.ok(dial === 'dev:5173' || (project === 'a' && dial === 'dev:5174'))
        }
        const path = join(configDir(project), fileName)
        const config = kind === 'caddy' ? caddyConfig(routes)
            : Object.fromEntries(Object.entries(routes).map(([host, dial]) => [host, Number(dial.split(':')[1])]))
        const snapshotText = JSON.stringify(config)
        await writeFile(path + '.new', snapshotText)
        await rename(path + '.new', path)
        if (evidence) await copyFile(path, join(evidence, ++revision + '-' + project + '-' + fileName))
        if (reload && kind === 'caddy') {
            compose('exec', '-T', 'gateway-' + project, 'caddy', 'reload', '--config', '/routes/caddy.json',
                '--address', 'unix//tmp/preview-admin.sock')
        } else if (reload) {
            const digest = createHash('sha256').update(snapshotText).digest('hex')
            assert.equal(compose('exec', '-T', 'gateway-' + project, '/gateway', 'reload', digest), digest)
        }
    }

    return {
        snapshot,
        validate() {
            const resolved = JSON.parse(compose('config', '--format', 'json'))
            for (const project of ['a', 'b']) {
                const inner = 'inner-' + project
                const edge = 'edge-' + project
                const app = resolved.services['app-' + project]
                const gateway = resolved.services['gateway-' + project]
                assert.equal(resolved.networks[inner].internal, true)
                assert.equal(resolved.networks[inner].driver_opts[bridgeMode], 'isolated')
                assert.deepEqual(Object.keys(app.networks), [inner])
                assert.equal(app.ports?.length || 0, 0)
                assert.equal(app.volumes?.length || 0, 0)
                assert.deepEqual(Object.keys(gateway.networks).sort(), [edge, inner].sort())
                assert.ok(gateway.networks[edge].aliases.includes('preview-ingress'))
                assert.equal(gateway.networks[edge].gw_priority, 1)
                assert.equal(gateway.ports.length, 1)
                assert.equal(gateway.ports[0].host_ip, '127.0.0.1')
                assert.equal(gateway.ports[0].target, 8080)
                assert.equal(gateway.sysctls['net.ipv4.ip_forward'], '0')
                assert.equal(gateway.volumes.length, 1)
                assert.equal(gateway.volumes[0].read_only, true)
            }
        },
        start() { compose('up', '--build', '-d') },
        stop() { compose('down', '--volumes', '--rmi', 'local') },
        async collect() {
            if (!evidence) return
            for (const [file, args] of [
                ['containers.json', ['ps', '--all', '--format', 'json']],
                ['services.log', ['logs', '--no-color', '--timestamps', '--tail', '200']],
            ]) {
                try { await writeFile(join(evidence, file), compose(...args) + '\n') }
                catch (error) { console.error('Diagnostic collection failed:', file, error.message) }
            }
        },
        versions() {
            console.log('Docker server', run(['version', '--format', '{{.Server.Version}}']))
            for (const service of ['app-a', 'gateway-a']) {
                console.log(service, run(['inspect', '--format', '{{.Image}}', compose('ps', '-q', service)]))
            }
        },
        ports() {
            return Object.fromEntries(['a', 'b'].map(project => {
                const binding = compose('port', 'gateway-' + project, '8080')
                assert.match(binding, /^127\.0\.0\.1:\d+$/)
                return [project, Number(binding.split(':')[1])]
            }))
        },
        updateA() {
            compose('exec', '-T', 'app-a', 'node', '-e',
                "require('node:fs').writeFileSync('/tmp/preview-A1/value.js', 'export const value = \"changed\"')")
        },
        checkPrivate(project) {
            const inner = name + '_inner-' + project
            const edge = name + '_edge-' + project
            function interfaces(service, owner = project) {
                const id = compose('ps', '-q', service + '-' + owner)
                return JSON.parse(run(['inspect', '--format', '{{json .NetworkSettings.Networks}}', id]))
            }
            const gateway = interfaces('gateway')
            const app = interfaces('app')
            assert.deepEqual(Object.keys(app), [inner])
            assert.deepEqual(Object.keys(gateway).sort(), [edge, inner].sort())
            assert.equal(run(['network', 'inspect', '--format', '{{.Internal}}', inner]), 'true')
            const options = JSON.parse(run(['network', 'inspect', '--format', '{{json .Options}}', inner]))
            assert.equal(options[bridgeMode], 'isolated')

            const peer = project === 'a' ? 'b' : 'a'
            const peerAddress = interfaces('app', peer)[name + '_inner-' + peer].IPAddress
            const identity = compose('exec', '-T', 'app-' + peer, 'node', '--input-type=module', '-e',
                `const reply = await fetch('http://' + process.argv[1] + ':5173/identity', {signal: AbortSignal.timeout(3000)})
                 process.stdout.write(await reply.text())`, peerAddress)
            assert.equal(identity, peer.toUpperCase() + '1', 'peer app must respond on its private address')

            const script = `const assert = require('node:assert/strict')
                const net = require('node:net')
                const dns = require('node:dns/promises')
                const [inside, outside, project, peer, peerAddress] = process.argv.slice(1)
                const blocked = (host, port, valid) => new Promise((resolve, reject) => {
                    const s = net.connect(port, host)
                    s.on('connect', () => { s.destroy(); reject(Error(host + ':' + port + ' reachable')) })
                    s.on('error', error => valid.includes(error.code) ? resolve() : reject(error))
                    s.setTimeout(3000, () => s.destroy(Object.assign(Error('timeout'), {code: 'ETIMEDOUT'})))
                })
                ;(async () => {
                    assert.equal((await dns.lookup('gateway-' + project)).address, inside)
                    for (const port of [8080, 2019, 8401]) await blocked(inside, port, ['ECONNREFUSED'])
                    const unreachable = ['ENETUNREACH', 'EHOSTUNREACH', 'ETIMEDOUT', 'ECONNREFUSED']
                    await blocked(outside, 8080, unreachable)
                    await blocked(peerAddress, 5173, unreachable)
                    await assert.rejects(dns.lookup('app-' + peer),
                        error => ['ENOTFOUND', 'EAI_AGAIN'].includes(error.code), 'peer app DNS must not resolve')
                    assert.ok(!require('node:fs').existsSync('/routes'))
                })().catch(error => { console.error(error); process.exitCode = 1 })`
            compose('exec', '-T', 'app-' + project, 'node', '-e', script,
                gateway[inner].IPAddress, gateway[edge].IPAddress, project, peer, peerAddress)
        },
        offlineA() { compose('stop', 'app-a') },
        stopGatewayA() { compose('stop', 'gateway-a') },
        startGatewayA() { compose('start', 'gateway-a') },
    }
}
