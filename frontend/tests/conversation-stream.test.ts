import { computed, reactive } from 'vue'
import { expect, it, vi } from 'vitest'
import { timeline, toolStatus } from '../src/workbench/activity'
import type { ActiveTool, Feed, Message } from '../src/workbench/api'
import { messageKey, reconcile, subscribe } from '../src/workbench/conversationStream'
import { publicRead } from '../src/workbench/publicRead'
import { mockStreams } from './streamFixture'

const skill = { id: 'a', name: 'Skill A', scope: 'project' }
const pending: Message = { messageId: 'input:7', requestId: 'R1', selectedSkills: [skill], seq: 7,
    role: 'pending', text: 'T', calls: '[]', tool_name: null, provider_id: null, recorded_at: '1' }
const formal: Message = { ...pending, seq: 31, role: 'user', run_id: 'one', recorded_at: '3' }
const assistant: Message = { ...formal, requestId: undefined, messageId: 'record:30', seq: 30,
    role: 'assistant', text: 'working', calls: '[]', selectedSkills: undefined, recorded_at: '2' }

it('pending 原位成为正式消息，迟到投影无法覆盖已保存的选择和身份', () => {
    const feed: Feed = { runs: [], messages: [pending, assistant] }
    const merge = reconcile(feed)
    merge({ messages: [formal] })
    merge({ messages: [formal, pending] })
    expect(feed.messages).toEqual([assistant, formal])
    const row = timeline(feed).at(-1)!
    expect(row.kind === 'message' && row.message.selectedSkills).toEqual([skill])
    expect(row.key).toBe(messageKey(pending))
})

it('重连后只接受新连接的首帧和增量，切页与卸载丢弃仍在排队的旧回调', async () => {
    vi.useFakeTimers()
    const opened = mockStreams()
    const post = vi.fn()
    vi.stubGlobal('fetch', post)
    const snapshot = vi.fn(), change = vi.fn(), interrupted = vi.fn()
    const close = subscribe('A', snapshot, change, interrupted)
    const old = opened[0]!
    old.frame('snapshot', { runs: [], messages: [pending] })
    old.onerror!()
    expect(old.closed).toBe(true)
    old.frame('update', { messages: [assistant] })
    await vi.advanceTimersByTimeAsync(500)
    const fresh = opened[1]!
    fresh.frame('snapshot', { runs: [], messages: [formal] })
    old.frame('snapshot', { runs: [], messages: [pending] })
    fresh.frame('update', { foregrounds: [] })
    expect(snapshot).toHaveBeenCalledTimes(2)
    expect(snapshot.mock.lastCall?.[0].messages).toEqual([formal])
    expect(change).toHaveBeenCalledExactlyOnceWith({ foregrounds: [] })
    close()
    const end = subscribe('B', snapshot, change, interrupted)
    expect(opened[2]!.url).toBe('/api/workbench/conversations/B/events')
    fresh.frame('update', { messages: [pending] })
    end()
    await vi.advanceTimersByTimeAsync(60000)
    expect(opened).toHaveLength(3)
    expect(opened.every(source => source.closed)).toBe(true)
    expect(change).toHaveBeenCalledTimes(1)
    expect(post).not.toHaveBeenCalled()
})

it('首帧以前的增量或损坏的帧触发新快照恢复', async () => {
    vi.useFakeTimers()
    const opened = mockStreams(), update = vi.fn()
    const close = subscribe('A', vi.fn(), update, vi.fn())
    opened[0]!.frame('update', { messages: [pending] })
    await vi.advanceTimersByTimeAsync(500)
    opened[1]!.dispatchEvent(new MessageEvent('snapshot', { data: '{' }))
    await vi.advanceTimersByTimeAsync(1000)
    opened[2]!.frame('snapshot', { runs: [], messages: [] })
    opened[2]!.frame('update', { messages: [formal] })
    expect(update).toHaveBeenCalledExactlyOnceWith({ messages: [formal] })
    close()
})

it('小输出只更新现有调用的预览；两种无退出码的外部回执沿通用活动路径配对', () => {
    const tool: ActiveTool = { id: 'internal', run_id: 'one', assistant_seq: 30, provider_id: 'dup',
        name: 'external.read', frames: [] }
    function proposal(seq: number): Message {
        return { ...assistant, messageId: 'record:' + seq, seq, recorded_at: String(seq), text: '',
            calls: JSON.stringify([{ name: 'external.read', id: 'dup', arguments: JSON.stringify({ turn: seq }) }]) }
    }
    function receipt(seq: number, source: number, result: unknown): Message {
        return { ...assistant, messageId: 'record:' + seq, seq, recorded_at: String(seq), role: 'tool',
            assistant_seq: source, provider_id: 'dup', tool_name: 'external.read', text: JSON.stringify(result) }
    }
    const feed: Feed = reactive({ runs: [], messages: [proposal(30), proposal(31)], activeTools: [tool] })
    const merge = reconcile(feed)
    const render = vi.fn(() => timeline(feed)), entries = computed(render)
    expect(entries.value).toHaveLength(2)
    merge({ activeTools: [{ ...tool, frames: [{ channel: 'stdout', text: 'bounded' }] }] })
    expect(entries.value[0]?.kind === 'tool' && entries.value[0].live?.frames[0]?.text).toBe('bounded')
    expect(render).toHaveBeenCalledTimes(1)
    const success = { invocation: 'next', operationStatus: 'SUCCEEDED', value: { answer: 7 } }
    const failure = { invocation: 'internal', operationStatus: 'FAILED', detail: 'fixture failure' }
    merge({ removedActiveToolIds: ['internal'], messages: [receipt(32, 31, success), receipt(33, 30, failure)] })
    const rows = entries.value.filter(row => row.kind === 'tool')
    expect(rows.map(row => [row.values.turn, row.result, toolStatus(row).tone])).toEqual([
        [30, failure, 'bad'], [31, success, 'good'],
    ])
    expect(feed.activeTools).toEqual([])
})

it('面板在途 GET 后的多次失效合并重读，旧读和卸载后的结果都不能覆盖展示', async () => {
    const waiting: ((value: string) => void)[] = []
    const read = vi.fn(() => new Promise<string>(resolve => waiting.push(resolve)))
    const apply = vi.fn()
    const panel = publicRead(read, apply)
    const first = panel.refresh()
    for (let i = 0; i < 100; i++) expect(panel.refresh()).toBe(first)
    expect(read).toHaveBeenCalledTimes(1)
    waiting.shift()!('old')
    await Promise.resolve()
    expect(apply).not.toHaveBeenCalled()
    expect(read).toHaveBeenCalledTimes(2)
    waiting.shift()!('current')
    await first
    expect(apply).toHaveBeenCalledExactlyOnceWith('current')
    const last = panel.refresh()
    panel.close()
    waiting.shift()!('disposed')
    await last
    expect(apply).toHaveBeenCalledTimes(1)
})
