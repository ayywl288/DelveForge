import { createApp, nextTick } from 'vue'
import { expect, it, vi } from 'vitest'
import Transcript from '../src/workbench/Transcript.vue'
import { previews, type Message } from '../src/workbench/api'
import { previewPresentation, timeline } from '../src/workbench/activity'

it('宿主回执显示操作状态和有界返回值，工具记录不生成按钮，回复保留精确链接', async () => {
    const url = 'http://p-00112233445566778899aabb.localhost:43456'
    const other = 'http://p-aaaaaaaaaaaaaaaaaaaaaaaa.localhost:43456'
    function operation(seq: number, tool: string, status: string, value?: Record<string, unknown>): Message {
        return { seq, role: 'tool', tool_name: tool, calls: '[]', provider_id: 'op-' + seq, recorded_at: '',
            text: JSON.stringify({ invocation: 'op-' + seq, operationStatus: status, value,
                detail: status === 'FAILED' ? '记录不存在' : undefined }) }
    }
    const messages = [
        operation(1, 'Lookup', 'SUCCEEDED', { ref: 42, url: other, text: 'x'.repeat(16384) + '结尾' }),
        operation(2, 'Lookup', 'FAILED'),
        operation(3, 'Preview', 'FAILED', { url: other }),
        operation(4, 'Preview', 'SUCCEEDED', { action: 'register', routeId: 'allowed', url }),
        operation(5, 'Preview', 'SUCCEEDED', { url: 'https://example.org/?next=' + other }),
    ]
    expect(previewPresentation(messages, ['allowed']).links).toEqual([url])
    const page = url + '/guide/index.html?mode=demo#examples'
    messages.push({ seq: 6, role: 'assistant', recorded_at: '', calls: '[]', tool_name: null,
        provider_id: null, text: '[查看示例](' + page + ')' })
    const root = document.createElement('div')
    const app = createApp(Transcript, { projectId: 'p', conversation: 'c', entries: timeline({ messages, runs: [], activePreviewRouteIds: ['allowed'] }),
        runs: [] })
    app.mount(root)
    try {
        expect(Array.from(root.querySelectorAll('a'), link => link.href)).toEqual([page])
        root.querySelector<HTMLButtonElement>('.work-history button')!.click()
        await nextTick()
        const rows = Array.from(root.querySelectorAll('.tool-event'))
        expect(rows.map(row => row.getAttribute('data-tone'))).toEqual(['good', 'bad', 'bad', 'good', 'good'])
        expect(rows[0]!.textContent).toContain('"ref": 42')
        expect(rows[0]!.textContent).not.toContain('结尾')
        expect(rows[1]!.textContent).toContain('记录不存在')
        expect(root.querySelector('.activity-warning')?.textContent).toBe('2 次失败')
        expect(root.textContent).not.toMatch(/stdout|stderr|退出状态未知|查看已捕获输出/)
        expect(rows[3]!.textContent).toContain(url)
        expect(Array.from(root.querySelectorAll('a'), link => link.href)).toEqual([page])
    } finally { app.unmount() }
})

it('按宿主回执移除已撤销的地址，保留同端口的新路由和原始活动结果', () => {
    const first = 'http://p-' + 'a'.repeat(24) + '.localhost:42080'
    const fresh = 'http://p-' + 'b'.repeat(24) + '.localhost:42080'
    const preview = (seq: number, status: string, value: Record<string, unknown>): Message => ({
        seq, role: 'tool', tool_name: 'Preview', calls: '[]', provider_id: 't' + seq, recorded_at: '',
        text: JSON.stringify({ invocation: 'i' + seq, operationStatus: status, value }),
    })
    const messages = [
        preview(1, 'SUCCEEDED', { action: 'register', routeId: 'original', port: 5173, url: first }),
        preview(2, 'FAILED', { action: 'revoke', routeId: 'original' }),
        preview(3, 'SUCCEEDED', { action: 'register', routeId: 'new', port: 5173, url: fresh }),
    ]
    expect(previewPresentation(messages, ['original', 'new']).links).toEqual([fresh, first])
    messages.push(preview(4, 'SUCCEEDED', { action: 'revoke', routeId: 'original', port: 5173 }))
    messages.push({ ...messages[0]!, seq: 5, role: 'assistant', tool_name: null, text: '原链接 ' + first })
    expect(previewPresentation(messages, ['new']).links).toEqual([fresh])
    const rows = timeline({ messages, runs: [], activePreviewRouteIds: ['new'] })
    expect(rows[0]?.kind === 'tool' && rows[0].result?.operationStatus).toBe('SUCCEEDED')
    expect(rows[0]?.kind === 'tool' && rows[0].previewState).toBe('revoked')
    expect(rows[2]?.kind === 'tool' && rows[2].previewState).toBeUndefined()
})

it.each([
    { active: [], label: '此预览已不在当前环境的登记中。' },
    { active: null, label: '暂时无法确认此预览的登记状态。' },
])('隐藏不再有效或未核实的原生快捷入口，历史仍可阅读（$label）', ({ active, label }) => {
    const url = 'http://p-' + 'a'.repeat(24) + '.localhost:42080'
    const tool: Message = { seq: 1, role: 'tool', tool_name: 'Preview', calls: '[]', provider_id: 't',
        recorded_at: '', text: JSON.stringify({ invocation: 'r', operationStatus: 'SUCCEEDED',
            value: { action: 'register', routeId: 'r', port: 5173, url } }) }
    const messages = [tool, { ...tool, seq: 2, role: 'assistant', tool_name: null, text: '当时登记的 URL 为 ' + url }]
    const feed = { messages, runs: [], activePreviewRouteIds: active }
    expect(previewPresentation(messages, active).links).toEqual([])
    const root = document.createElement('div')
    const app = createApp(Transcript, { projectId: 'p', conversation: 'c', entries: timeline(feed), runs: [] })
    app.mount(root)
    try {
        expect(root.querySelector('.preview-link')).toBeNull()
        expect(root.textContent).toContain(url)
        expect(root.textContent).toContain(label)
        expect(root.textContent).not.toContain('已撤销')
    } finally { app.unmount() }
})

it('显示模型原始调用，并在按字节翻页后还原跨页中文输出', async () => {
    const call = { id: 'original', name: 'Bash', arguments: '{"command": "pwd"}' }
    const base = { recorded_at: '', tool_name: null, provider_id: null }
    const messages: Message[] = [
        { ...base, seq: 1, role: 'assistant', text: '', calls: JSON.stringify([call]) },
        { ...base, seq: 2, role: 'tool', provider_id: call.id, tool_name: 'Bash', calls: '[]',
            text: JSON.stringify({ invocation: 'inv', capturedBytes: 3, exit: 0 }) },
    ]
    const pages = [[0xe6], [0x9d, 0xbe]]
    vi.stubGlobal('fetch', vi.fn(async () => {
        const bytes = pages.shift()!
        return new Response(JSON.stringify({ chunks: [{ channel: 'stdout', base64: btoa(String.fromCharCode(...bytes)) }],
            bytes: 3, next: pages.length ? 1 : 3, gap: false }))
    }))
    const root = document.createElement('div')
    const app = createApp(Transcript, { projectId: 'p', conversation: 'example', entries: timeline({ messages, runs: [] }), runs: [] })
    app.mount(root)
    try {
        expect(root.textContent).toContain(call.arguments)
        for (const label of ['查看已捕获输出', '加载下一页']) {
            Array.from(root.querySelectorAll('button')).find(button => button.textContent === label)!.click()
            for (let i = 0; i < 12; i++) { await Promise.resolve(); await nextTick() }
        }
        expect(root.textContent).toContain('[stdout] 松')
    } finally { app.unmount() }
})

it('只将网关生成的本机域名显示为预览，并分别标记显示截断、捕获缺口和未知退出码', async () => {
    const url = 'http://p-00112233445566778899aabb.localhost:43456'
    expect(previews('https://example.org http://127.0.0.1:1234')).toEqual([])
    const message: Message = {seq: 2, role: 'tool', calls: '[]', provider_id: 'provider-1',tool_name:'Bash',recorded_at:'',
        text: JSON.stringify({invocation: 'call', stdout: url, exit: null, capturedBytes: 10, displayTruncated: true, outputGap: true})}
    const fetcher = vi.fn(async () => new Response(JSON.stringify({chunks: [{channel:'stderr',base64:btoa('hello')}],bytes:5,next:5,gap:true})))
    vi.stubGlobal('fetch',fetcher)
    const root = document.createElement('div')
    const app = createApp(Transcript, { projectId: 'p', conversation: 'conv', entries: timeline({ messages: [message], runs: [] }), runs: [] })
    app.mount(root)
    try {
        expect(root.querySelector('a')).toBeNull()
        expect(previewPresentation([message]).links).toEqual([url])
        expect(root.textContent).toContain('退出状态未知')
        expect(root.textContent).toContain('部分输出未捕获')
        expect(root.textContent).toContain('部分已捕获输出')
        root.querySelector('button')!.click()
        for(let i=0;i<12;i++){await Promise.resolve();await nextTick()}
        expect(fetcher).toHaveBeenCalledWith('/api/workbench/conversations/conv/outputs/call?offset=0',{method:'GET'})
        expect(root.textContent).toContain('[stderr] hello')
    } finally {app.unmount()}
})
