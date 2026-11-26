import { mkdir, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'

export const artifact = Buffer.alloc(1024 * 1024)
for (let offset = 0; offset < artifact.length; offset++) artifact[offset] = offset % 251

const page = `<!doctype html><html><body><p id="value"></p><script type="module" src="/app.js"></script></body></html>`
const client = `import { value } from './value.js'
const show = (v) => { document.querySelector('#value').textContent = v }
show(value)
import.meta.hot.accept('./value.js', (module) => show(module.value))
import.meta.hot.on('fixture:pong', (id) => { window.fixturePong = id })
window.fixturePing = (id) => import.meta.hot.send('fixture:ping', id)
`

export function setValue(root, value) {
    return writeFile(join(root, 'value.js'), 'export const value = ' + JSON.stringify(value) + '\n')
}

function serveFixture(id, request, response, next) {
    const path = new URL(request.url, 'http://fixture.localhost').pathname
    switch (path) {
        case '/identity':
            response.end(id)
            return
        case '/download': {
            const range = request.headers.range
            response.setHeader('Accept-Ranges', 'bytes')
            response.setHeader('Content-Type', 'application/octet-stream')
            response.setHeader('Content-Disposition', 'attachment; filename="fixture.bin"')
            if (!range) {
                response.setHeader('Content-Length', artifact.length)
                response.end(artifact)
                return
            }
            const match = /^bytes=(\d+)-(\d+)$/.exec(range)
            if (!match || +match[1] > +match[2] || +match[2] >= artifact.length) {
                response.writeHead(416, { 'Content-Range': 'bytes */' + artifact.length })
                response.end()
                return
            }
            const start = +match[1]
            const end = +match[2]
            response.writeHead(206, {
                'Content-Range': `bytes ${start}-${end}/${artifact.length}`,
                'Content-Length': end - start + 1,
            })
            response.end(artifact.subarray(start, end + 1))
            return
        }
        case '/stream': {
            response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' })
            const send = () => response.write(`data: ${id}\n\n`)
            send()
            const timer = setInterval(send, 150)
            response.on('close', () => clearInterval(timer))
            return
        }
        case '/config/':
        case '/load':
        case '/routes':
        case '/lookup/history':
        case '/api/workbench/projects':
            response.writeHead(404)
            response.end('fixture app ' + id)
            return
        default:
            next()
    }
}

export async function startApp(vite, root, id, host, port) {
    await mkdir(root, { recursive: true })
    await Promise.all([
        writeFile(join(root, 'index.html'), page),
        writeFile(join(root, 'app.js'), client),
        setValue(root, id),
    ])
    const server = await vite.createServer({
        configFile: false,
        root,
        logLevel: 'error',
        server: { host, port, strictPort: true, watch: { usePolling: true, interval: 100 } },
        plugins: [{
            name: 'preview-fixture',
            configureServer(server) {
                server.middlewares.use((request, response, next) => serveFixture(id, request, response, next))
                server.ws.on('fixture:ping', (token, client) => client.send('fixture:pong', token))
            },
        }],
    })
    await server.listen()
    return server
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    const vite = await import('vite')
    for (const [index, id] of process.argv.slice(2).entries()) {
        await startApp(vite, join(tmpdir(), 'preview-' + id), id, '0.0.0.0', 5173 + index)
    }
}
