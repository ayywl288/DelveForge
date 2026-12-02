import { mockStreams } from './streamFixture'
import { createApp, h, nextTick, ref } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import { previewPresentation, recordedChanges, timeline, toolStatus, type ToolActivity } from '../src/workbench/activity'
import WorkbenchNavigation from '../src/workbench/WorkbenchNavigation.vue'
import WorkbenchDetails from '../src/workbench/WorkbenchDetails.vue'
import { type Feed, type Foreground, type Message } from '../src/workbench/api'
import { useWorkbench } from '../src/workbench/useWorkbench'

function message(seq: number, run_id: string, role: string, name = 'Edit', exit = 0): Message {
    return { seq, run_id, role, provider_id: role === 'tool' ? 'repeat' : null, tool_name: role === 'tool' ? name : null,
        recorded_at: '', calls: role === 'assistant' ? JSON.stringify([{ id: 'repeat', name,
            arguments: JSON.stringify({ path: 'notes.md', old: 'A', new: 'B' }) }]) : '[]',
        text: role === 'tool' ? JSON.stringify({ exit, invocation: 'inv-' + seq }) : null }
}

it('相同提供方标识跨轮、跨 Run 仍配到正确的参数、回执和前台输出', () => {
    const feed: Feed = { runs: [], messages: [message(1, 'a', 'assistant'), message(2, 'a', 'tool'),
        message(3, 'a', 'assistant', 'Bash'), message(4, 'a', 'tool', 'Bash', 2),
        message(5, 'b', 'assistant', 'Write')], activeTools: [{ id: 'live', run_id: 'b', assistant_seq: 5,
        provider_id: 'repeat', name: 'Write', frames: [{ channel: 'stdout', text: '工作中' }] }] }
    const rows = timeline(feed) as ToolActivity[]
    expect(rows.map(r => toolStatus(r).label)).toEqual(['已完成', '退出码 2', '执行中'])
    expect(rows.map(r => r.result?.invocation)).toEqual(['inv-2','inv-4',undefined])
    expect(toolStatus(rows[2]!, 'BLOCKED').label).toBe('待核对')
    expect(toolStatus({ ...rows[2]!, result: { notStarted: true } }).label).toBe('未开始')
    expect(toolStatus({ ...rows[2]!, result: { exit: null } }).label).toBe('退出状态未知')
    expect(recordedChanges(rows).map(r => r.key)).toEqual([rows[0]!.key])
})

it('同一网关端口的预览按最近出现排序，保留各自的主机和链接', () => {
    const url = (letter: string) => 'http://p-' + letter.repeat(24) + '.localhost:51300'
    const messages = [url('a'), url('b'), url('a')].map((text, i) => ({ ...message(i, 'a', 'assistant'), text }))
    const links = previewPresentation(messages).links
    expect(links).toEqual([url('a'),url('b')])
    const root = document.createElement('div')
    const app = createApp(WorkbenchDetails, { mode: 'workspace', pending: false, changes: [], previews: links,
        project: { id: 'p', name: '项目', workcopy: 'p', state: 'READY', detail: null } })
    app.mount(root)
    try {
        const anchors = Array.from(root.querySelectorAll('a'))
        expect(anchors.map(a => a.href)).toEqual(links.map(u => u + '/'))
        expect(anchors[0]?.textContent).toContain('打开本机预览' + new URL(links[0]!).host)
        expect(anchors[1]?.textContent).toContain('打开较早的预览' + new URL(links[1]!).host)
    } finally { app.unmount() }
})

it('文件面板只列出有成功回执和原始路径的写入', () => {
    const rows = timeline({ runs: [], messages: [message(1, 'a','assistant','Write'), message(2, 'a','tool','Write',2),
        message(3,'a','assistant','Bash'), message(4,'a','tool','Bash'),
        message(5,'b','tool','Edit'), message(6,'b','assistant','Edit'), message(7,'b','tool','Edit')] })
    expect(recordedChanges(rows).map(r => [r.name,r.values.old,r.values.new])).toEqual([['Edit','A','B']])
})

const response = (v: unknown) => new Response(JSON.stringify(v))
const project = (id: string) => ({ id, name: id, workcopy: id, state: 'READY', detail: null })
const conv = (id: string) => ({ id, title: id, project_id: id[0] })
it('侧栏圆环跟随正在运行的对话和折叠项目，占用释放后移除', async () => {
    const selected = ref('A')
    const owners = ref<Foreground[]>([
        { projectId: 'A', conversationId: 'A1', state: 'RUNNING' },
        { projectId: 'B', conversationId: 'B1', state: 'RUNNING' },
    ])
    const root = document.createElement('div')
    const app = createApp({ setup: () => () => h(WorkbenchNavigation, {
        projects: [project('A'), project('B')], projectId: selected.value,
        conversations: [conv(selected.value + '1'), conv(selected.value + '2')],
        conversationId: selected.value + '2', foregrounds: owners.value,
    }) })
    app.mount(root)
    const markedRows = () => Array.from(root.querySelectorAll('.project-tree [aria-label="任务正在执行"]'),
        indicator => indicator.closest('button')?.title)
    try {
        expect(markedRows()).toEqual(['A1', 'B'])
        selected.value = 'B'
        await nextTick()
        expect(markedRows()).toEqual(['A', 'B1'])
        owners.value = [owners.value[0]!, { projectId: 'B', conversationId: 'B1', state: 'STOPPING' }]
        await nextTick()
        expect(markedRows()).toEqual(['A'])
        expect(root.textContent).toContain('正在停止')
        owners.value = []
        await nextTick()
        expect(markedRows()).toEqual([])
    } finally { app.unmount() }
})

let cleanup: (() => void) | undefined
afterEach(() => { cleanup?.(); cleanup = undefined; vi.unstubAllGlobals(); localStorage.clear(); sessionStorage.clear() })

async function mount(receive: (body: { requestId: string; text: string; selectedSkillIds: string[]; requestLimit?: number }) => Promise<Response>,
    readFeed: (path: string) => Response | Promise<Response> = () => response({ runs: [], messages: [] })) {
    const streams = mockStreams(async url => {
        const path = url.replace('/api/workbench', '').replace(/\/events$/, '')
        return (await readFeed(path)).json()
    })
    vi.stubGlobal('fetch', vi.fn(async (address: string, init: RequestInit) => {
        const path = address.replace('/api/workbench', '')
        if (path === '/projects') return response([project('A'), project('B')])
        if (path === '/settings') return response({})
        if (path === '/projects/A/conversations') return response([conv('A1'),conv('A2')])
        if (path === '/projects/B/conversations') return response([conv('B1')])
        if (path.endsWith('/messages')) return receive(JSON.parse(String(init.body)))
        throw Error('意外请求 ' + path)
    }))
    let wb!: ReturnType<typeof useWorkbench>
    const app = createApp({ setup() { wb = useWorkbench(); return () => h('div') } })
    app.mount(document.createElement('div'))
    cleanup = () => app.unmount()
    await vi.waitFor(() => expect(wb.loading.value).toBe(false))
    return { ...wb, streams }
}

it('切换对话等候新数据时保留前台标记，新快照到达后立即更新', async () => {
    const owners = [{ projectId: 'A', conversationId: 'A1', state: 'RUNNING' }]
    let complete!: (value: Response) => void
    const wb = await mount(async () => response({}), path => path === '/conversations/A2'
        ? new Promise(resolve => { complete = resolve })
        : response({ runs: [], messages: [], foregrounds: owners }))
    const switching = wb.selectConversation('A2')
    expect(wb.feed.value.foregrounds).toEqual(owners)
    complete(response({ runs: [], messages: [], foregrounds: [] }))
    await switching
    await vi.waitFor(() => expect(wb.feed.value.foregrounds).toEqual([]))
})

it('切换项目后找回所选对话和草稿，刷新同一标签页仍可继续输入', async () => {
    let wb = await mount(async () => response({}))
    await wb.selectConversation('A2')
    wb.draft.value = 'A 的草稿'
    await wb.selectProject('B')
    wb.draft.value = 'B 的草稿'
    await wb.selectProject('A')
    expect([wb.conversationId.value, wb.draft.value]).toEqual(['A2','A 的草稿'])
    cleanup!()
    wb = await mount(async () => response({}))
    expect([wb.projectId.value, wb.conversationId.value, wb.draft.value]).toEqual(['A','A2','A 的草稿'])
})

it('在提交期间切换对话，迟到的确认只清理原草稿，同一次连按只发一条', async () => {
    let settle!: (value: Response) => void
    const receive = vi.fn(() => new Promise<Response>(resolve => { settle = resolve }))
    const wb = await mount(receive)
    wb.draft.value = '给 A'
    const sent = wb.send()
    expect(await wb.send()).toBe(false)
    await wb.selectProject('B')
    wb.draft.value = '给 B'
    settle(response({ sequence: 1, runId: 'run-A' }))
    expect(await sent).toBe(true)
    expect(receive).toHaveBeenCalledTimes(1)
    expect(wb.draft.value).toBe('给 B')
    await wb.selectProject('A')
    expect(wb.draft.value).toBe('')
})

it('确认丢失后刷新重试沿用原请求标识，收到成功确认后清除草稿', async () => {
    const ids: string[] = []
    const receive = vi.fn(async (body: {requestId: string}) => {
        ids.push(body.requestId)
        if (ids.length === 1) throw Error('连接中断')
        return response({ sequence: 3, runId: 'one' })
    })
    let wb = await mount(receive)
    wb.draft.value = '请保留输入'
    expect(await wb.send()).toBe(false)
    expect(wb.error.value).toBe('连接中断')
    cleanup!()
    wb = await mount(receive)
    expect(await wb.retry(ids[0]!)).toBe(true)
    await nextTick()
    expect(ids).toHaveLength(2)
    expect(ids[1]).toBe(ids[0])
    expect(wb.draft.value).toBe('')
    expect(wb.notice.value).toContain('消息已保存')
})

it.each(['ACK 先到', '正式投影先到'])('%s 时确认仅更新投递提示，保持一条已消费输入', async order => {
    let requestId = '', confirm!: (value: Response) => void
    const receive = vi.fn((body: { requestId: string }) => {
        requestId = body.requestId
        return new Promise<Response>(resolve => { confirm = resolve })
    })
    const wb = await mount(receive)
    wb.draft.value = 'T'
    const sending = wb.send()
    const pending: Message = { ...message(7, 'run', 'pending'), messageId: 'input:7', requestId,
        text: 'T', selectedSkills: [{ id: 'a', name: 'A', scope: 'project' }] }
    const formal = { ...pending, role: 'user', seq: 18 }
    const stream = wb.streams[0]!
    stream.frame('update', { messages: [pending] })
    const acknowledge = () => confirm(response({ requestId, messageId: 'input:7',
        sequence: 7, runId: 'run', newlyStarted: false }))
    if (order === 'ACK 先到') {
        acknowledge()
        await sending
        expect(wb.feed.value.messages).toEqual([pending])
        stream.frame('update', { messages: [formal] })
    } else {
        stream.frame('update', { messages: [formal] })
        expect(wb.draft.value).toBe('T')
        acknowledge()
        await sending
    }
    stream.frame('update', { messages: [pending] })
    expect(wb.feed.value.messages).toEqual([formal])
    expect(timeline(wb.feed.value).map(row => row.key)).toEqual(['input:7'])
    expect(receive).toHaveBeenCalledTimes(1)
})

it.each(['ACK 先到', '投影先到'])('%s 时，原消息重试保留 A，较新同文草稿 B 不受迟到确认影响', async order => {
    const received: { requestId: string; text: string; selectedSkillIds: string[]; requestLimit?: number }[] = []
    let settle!: (result: Response) => void
    const wb = await mount(async body => {
        received.push(body)
        if (received.length === 1) throw new Error('受理后丢失确认')
        return new Promise(resolve => { settle = resolve })
    })
    wb.draft.value = 'T'
    wb.limit.value = 21
    wb.selectedSkillIds.value = ['user:a', 'user:a']
    expect(await wb.send()).toBe(false)
    const requestId = received[0]!.requestId
    wb.selectedSkillIds.value = ['user:b']
    wb.limit.value = 33
    const retry = wb.retry(requestId)
    expect(received).toHaveLength(2)
    expect(received[1]).toEqual({ requestId, text: 'T', selectedSkillIds: ['user:a'], requestLimit: 21 })
    const projection = { ...message(41, 'r', 'user'), text: 'T', requestId, messageId: 'input:7',
        selectedSkills: [{ id: 'user:a', name: 'a', scope: 'user' as const }] }
    const ack = () => settle(response({ requestId, messageId: 'input:7', sequence: 7, runId: 'r', newlyStarted: false }))
    if (order === '投影先到') {
        wb.streams[0]!.frame('update', { messages: [projection] })
        expect(wb.deliveries.value).toEqual([])
        ack()
        await retry
    } else {
        ack()
        await retry
        wb.streams[0]!.frame('update', { messages: [{ ...projection, seq: 7, role: 'pending' }] })
        wb.streams[0]!.frame('update', { messages: [projection] })
    }
    expect(wb.draft.value).toBe('T')
    expect(wb.selectedSkillIds.value).toEqual(['user:b'])
    expect(wb.limit.value).toBe(33)
    expect(wb.deliveries.value).toEqual([])
    expect(wb.feed.value.messages.map(m => [m.role, m.messageId, m.selectedSkills?.[0]?.id]))
        .toEqual([['user', 'input:7', 'user:a']])
    expect(received).toHaveLength(2)
})

it.each(['update', 'snapshot'] as const)('%s 确认受理后，迟到的传输错误保留成功状态和同文新草稿', async frame => {
    let requestId = '', fail!: (e: Error) => void
    let view: Feed = { runs: [], messages: [] }
    const wb = await mount(body => {
        requestId = body.requestId
        return new Promise<Response>((_, reject) => { fail = reject })
    }, () => response(view))
    wb.draft.value = 'T'
    wb.selectedSkillIds.value = ['user:a']
    const original = wb.send()
    wb.selectedSkillIds.value = ['user:b']
    wb.limit.value = 33
    const formal = { ...message(41, 'r', 'user'), text: 'T', requestId, messageId: 'input:7' }
    if (frame === 'snapshot') {
        view = { runs: [], messages: [formal] }
        vi.useFakeTimers()
        try {
            wb.streams[0]!.onerror!()
            await vi.advanceTimersByTimeAsync(500)
        } finally {
            vi.useRealTimers()
        }
    } else {
        wb.streams[0]!.frame('update', { messages: [formal] })
    }
    fail(new TypeError('HTTP 连接中断'))
    expect(await original).toBe(true)
    expect(wb.error.value).toBe('')
    expect(wb.notice.value).toBe('消息已保存')
    expect(wb.feed.value.messages).toEqual([formal])
    expect(wb.deliveries.value).toEqual([])
    expect([wb.draft.value, wb.selectedSkillIds.value, wb.limit.value]).toEqual(['T', ['user:b'], 33])
})

it.each([[504, true], [409, false]] as const)('流确认后 HTTP %i 保留对应的投递结果', async (status, accepted) => {
    let requestId = '', settle!: (response: Response) => void
    const wb = await mount(body => {
        requestId = body.requestId
        return new Promise(resolve => { settle = resolve })
    })
    wb.draft.value = 'T'
    const sending = wb.send()
    wb.streams[0]!.frame('update', { messages: [{ ...message(41, 'r', 'user'), requestId, messageId: 'input:7' }] })
    settle(new Response(JSON.stringify({ message: 'HTTP ' + status }), { status }))
    expect(await sending).toBe(accepted)
    expect(wb.error.value).toBe(accepted ? '' : 'HTTP ' + status)
    expect(wb.draft.value).toBe('T')
    expect(wb.feed.value.messages).toHaveLength(1)
})

it('A 的流确认和迟到错误不会替 B 确认或覆盖 B 的失败提示', async () => {
    let requestA = '', requestB = '', failA!: (e: Error) => void
    const wb = await mount(body => {
        if (!requestA) {
            requestA = body.requestId
            return new Promise<Response>((_, reject) => { failA = reject })
        }
        requestB = body.requestId
        return Promise.reject(new TypeError('B 的连接中断'))
    })
    wb.draft.value = 'T'
    wb.selectedSkillIds.value = ['user:a']
    const original = wb.send()
    wb.selectedSkillIds.value = ['user:b']
    wb.streams[0]!.frame('update', { messages: [{ ...message(41, 'r', 'user'), text: 'T',
        requestId: requestA, messageId: 'input:7' }] })
    expect(await wb.send()).toBe(false)
    failA(new TypeError('A 的连接中断'))
    expect(await original).toBe(true)
    expect(wb.deliveries.value.map(d => d.requestId)).toEqual([requestB])
    expect(wb.selectedSkillIds.value).toEqual(['user:b'])
    expect(wb.error.value).toBe('B 的连接中断')
    expect(wb.notice.value).toBe('')
})

it.each(['update', 'reconnect'] as const)('HTTP 已提示失败时由 %s 确认同一个请求，保留较新草稿', async frame => {
    let view: Feed = { runs: [], messages: [] }
    const receive = vi.fn(async () => { throw new TypeError('投递未确认') })
    const wb = await mount(receive, () => response(view))
    wb.draft.value = 'T'
    wb.selectedSkillIds.value = ['user:a']
    expect(await wb.send()).toBe(false)
    const requestId = wb.deliveries.value[0]!.requestId
    expect(wb.error.value).toBe('投递未确认')
    wb.selectedSkillIds.value = ['user:b']
    wb.limit.value = 33
    const formal = { ...message(22, 'r', 'user'), text: 'T', requestId, messageId: 'input:8',
        selectedSkills: [{ id: 'user:a', name: 'a', scope: 'user' }] }
    view = { messages: [formal], runs: [] }
    if (frame === 'reconnect') {
        vi.useFakeTimers()
        try {
            wb.streams[0]!.onerror!()
            await vi.advanceTimersByTimeAsync(500)
        } finally { vi.useRealTimers() }
    } else {
        wb.streams[0]!.frame('update', view)
    }
    expect(wb.error.value).toBe('')
    expect(wb.notice.value).toBe('消息已保存')
    expect(wb.feed.value.messages).toEqual([formal])
    expect(wb.deliveries.value).toEqual([])
    expect([wb.draft.value, wb.selectedSkillIds.value, wb.limit.value]).toEqual(['T', ['user:b'], 33])
    expect(receive).toHaveBeenCalledTimes(1)
})

it.each([
    [0, true], [0, false], [1, true], [1, false],
] as const)('并行投递中第 %i 次取得 ACK，ACK 先到=%s，只有同一请求的传输错误被消除', async (winner, ackFirst) => {
    const replies: ((result: Response) => void)[] = []
    const wb = await mount(() => new Promise(resolve => replies.push(resolve)))
    wb.draft.value = 'T'
    wb.selectedSkillIds.value = ['user:a']
    const original = wb.send(), requestId = wb.deliveries.value[0]!.requestId
    wb.selectedSkillIds.value = ['user:b']
    wb.limit.value = 33
    const attempts = [original, wb.retry(requestId)]
    const other = 1 - winner
    const ack = () => replies[winner]!(response({ sequence: 8, requestId, messageId: 'input:8', runId: null }))
    const fail = () => replies[other]!(new Response(null, { status: 504 }))
    if (ackFirst) {
        ack()
        expect(await attempts[winner]).toBe(true)
        fail()
        expect(await attempts[other]).toBe(true)
    } else {
        fail()
        expect(await attempts[other]).toBe(false)
        expect(wb.error.value).toContain('504')
        ack()
        expect(await attempts[winner]).toBe(true)
    }
    expect(wb.error.value).toBe('')
    expect(wb.notice.value).toBe('消息已保存，等待此对话继续')
    expect(wb.deliveries.value).toEqual([])
    expect([wb.draft.value, wb.selectedSkillIds.value, wb.limit.value]).toEqual(['T', ['user:b'], 33])
})

it.each([true, false])('明确的 409 不受同一请求的 ACK 和流覆盖，冲突先到=%s', async conflictFirst => {
    const replies: ((result: Response) => void)[] = []
    const wb = await mount(() => new Promise(resolve => replies.push(resolve)))
    wb.draft.value = 'T'
    const original = wb.send(), key = wb.deliveries.value[0]!.requestId
    const retry = wb.retry(key)
    wb.selectedSkillIds.value = ['user:b']
    const conflict = () => replies[0]!(new Response(JSON.stringify({ message: '提交内容冲突' }), { status: 409 }))
    const ack = () => replies[1]!(response({ sequence: 2, requestId: key, runId: 'r' }))
    if (conflictFirst) {
        conflict()
        expect(await original).toBe(false)
        ack()
        expect(await retry).toBe(true)
    } else {
        ack()
        expect(await retry).toBe(true)
        conflict()
        expect(await original).toBe(false)
    }
    wb.streams[0]!.frame('update', { messages: [{ ...message(9, 'r', 'user'), requestId: key, messageId: 'input:2' }] })
    expect(wb.error.value).toBe('提交内容冲突')
    expect(wb.notice.value).toBe('')
    expect(wb.draft.value).toBe('T')
    expect(wb.selectedSkillIds.value).toEqual(['user:b'])
})

it('匹配旧请求的确认不会清除其他操作已接管的同文错误', async () => {
    const wb = await mount(async () => { throw new Error('连接断开') })
    wb.draft.value = 'T'
    await wb.send()
    const key = wb.deliveries.value[0]!.requestId
    wb.error.value = '连接断开'
    wb.streams[0]!.frame('update', { messages: [{ ...message(9, 'r', 'user'), requestId: key, messageId: 'input:2' }] })
    expect(wb.error.value).toBe('连接断开')
    expect(wb.notice.value).toBe('')
    expect(wb.deliveries.value).toEqual([])
})

it('断线重连只关联已有 requestId，确认 A 时保留 B 的待交付记录', async () => {
    const requests: string[] = []
    const wb = await mount(async body => {
        requests.push(body.requestId)
        throw new Error('未取得确认 ' + body.requestId)
    })
    wb.draft.value = 'T'
    wb.selectedSkillIds.value = ['user:a']
    await wb.send()
    wb.selectedSkillIds.value = ['user:b']
    await wb.send()
    expect(new Set(requests).size).toBe(2)
    const [first, second] = requests
    // 增量同步就地更新已有消息数组。
    wb.streams[0]!.frame('update', { messages: [{ ...message(10, 'r', 'user'), requestId: first!, messageId: 'input:1' }] })
    expect(wb.deliveries.value.map(item => item.requestId)).toEqual([second])
    expect(wb.error.value).toBe('未取得确认 ' + second)
    expect(wb.notice.value).toBe('')
    expect(wb.selectedSkillIds.value).toEqual(['user:b'])
    expect(requests).toHaveLength(2)
})

it('恢复后的页面修改草稿并另行提交，旧实例的 ACK 只能删除旧交付', async () => {
    let original = '', settle!: (value: Response) => void
    const previous = await mount(body => {
        original = body.requestId
        return new Promise(resolve => { settle = resolve })
    })
    previous.draft.value = 'T'
    previous.selectedSkillIds.value = ['user:a']
    const inflight = previous.send()
    cleanup!()
    let newer = ''
    const restored = await mount(async body => {
        newer = body.requestId
        throw new Error('未取得确认')
    })
    expect(restored.draft.value).toBe('T')
    restored.selectedSkillIds.value = ['user:b']
    restored.limit.value = 33
    await restored.send()
    expect(newer).not.toBe(original)
    settle(response({ sequence: 11, requestId: original, messageId: 'input:11', newlyStarted: false }))
    await inflight
    cleanup!()
    const latest = await mount(vi.fn())
    expect(latest.draft.value).toBe('T')
    expect(latest.limit.value).toBe(33)
    expect(latest.selectedSkillIds.value).toEqual(['user:b'])
    expect(latest.deliveries.value.map(item => item.requestId)).toEqual([newer])
})

it('不改草稿另行提交也分配新 requestId，显式重试才复用旧请求', async () => {
    const received: string[] = []
    const wb = await mount(async body => { received.push(body.requestId); throw new Error('未取得确认') })
    wb.draft.value = 'T'
    await wb.send()
    await wb.send()
    await wb.retry(received[0]!)
    expect(new Set(received).size).toBe(2)
    expect(received[2]).toBe(received[0])
    expect(wb.deliveries.value).toHaveLength(2)
})

it('旧版无编辑版本的待交付记录可以原样重试，保留重名草稿', async () => {
    sessionStorage.setItem('delveforge.workbench.draft.A1', 'T')
    sessionStorage.setItem('delveforge.workbench.outgoing.A1', JSON.stringify({ id: 'old', text: 'T', requestLimit: 7 }))
    const received = vi.fn(async () => response({ requestId: 'old', messageId: null, sequence: 4, runId: 'r', newlyStarted: false }))
    const wb = await mount(received)
    expect(received).not.toHaveBeenCalled()
    await wb.retry('old')
    expect(received).toHaveBeenCalledWith({ text: 'T', selectedSkillIds: [], requestId: 'old', requestLimit: 7 })
    expect(wb.draft.value).toBe('T')
    expect(wb.deliveries.value).toEqual([])
})
