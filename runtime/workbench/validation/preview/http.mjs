import assert from 'node:assert/strict'
import http from 'node:http'
import { artifact } from './app.mjs'

export function request(port, host, path, options = {}) {
    return new Promise((resolve, reject) => {
        const req = http.request({
            hostname: '127.0.0.1', port, path, method: options.method || 'GET', agent: false,
            headers: { Host: host + ':' + port, ...options.headers },
        }, response => {
            const chunks = []
            response.on('data', chunk => chunks.push(chunk))
            response.on('end', () => resolve({
                status: response.statusCode, headers: response.headers, body: Buffer.concat(chunks),
            }))
            response.on('error', reject)
        })
        req.setTimeout(5000, () => req.destroy(new Error('fixture HTTP timeout')))
        req.on('error', reject)
        req.end()
    })
}

// 切换路由期间允许新请求短暂失败；已建立的长连接由独立断言持续观察。
export function routeAfterChange(port, host) {
    return request(port, host, '/identity').catch(error => {
        if (['ECONNREFUSED', 'ECONNRESET'].includes(error.code)) return null
        throw error
    })
}

export async function httpCases(port, host, id) {
    assert.equal((await request(port, host, '/identity')).body.toString(), id)
    const head = await request(port, host, '/download', { method: 'HEAD' })
    assert.equal(head.status, 200)
    assert.equal(head.body.length, 0)
    assert.equal(+head.headers['content-length'], artifact.length)
    const full = await request(port, host, '/download')
    assert.equal(full.status, 200)
    assert.deepEqual(full.body, artifact)
    assert.equal(full.headers['content-disposition'], 'attachment; filename="fixture.bin"')
    const partial = await request(port, host, '/download', { headers: { Range: 'bytes=131-255' } })
    assert.equal(partial.status, 206)
    assert.equal(partial.headers['content-range'], 'bytes 131-255/' + artifact.length)
    assert.deepEqual(partial.body, artifact.subarray(131, 256))
    const missing = await request(port, host, '/download', { headers: { Range: 'bytes=9999999-9999999' } })
    assert.equal(missing.status, 416)
}

export async function stream(port, host, id) {
    const state = { closed: false, bytes: 0 }
    return new Promise((resolve, reject) => {
        const req = http.get({ hostname: '127.0.0.1', port, path: '/stream', headers: { Host: host } }, response => {
            response.once('close', () => { state.closed = true })
            response.on('error', () => { state.closed = true })
            response.on('data', chunk => {
                state.bytes += chunk.length
                if (state.bytes === chunk.length) {
                    if (response.statusCode !== 200 || !chunk.toString().includes('data: ' + id)) {
                        req.destroy()
                        reject(new Error(id + ' did not open the expected stream'))
                    } else {
                        req.setTimeout(0)
                        resolve({ state, close: () => req.destroy() })
                    }
                }
            })
        })
        req.setTimeout(5000, () => req.destroy(new Error('stream startup timeout')))
        req.on('error', reject)
    })
}
