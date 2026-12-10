import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import ExternalApproval from '../src/workbench/ExternalApproval.vue'

const endpoint = '/api/workbench/conversations/chat/external-approval'
const unknown = {
    callId: 'original-call',
    runId: 'completed-run',
    action: { server: 'github', tool: 'merge_pull_request', arguments: '{"pullNumber":3}', review: null },
}

function mount() {
    const root = document.createElement('div')
    document.body.append(root)
    const app = createApp(ExternalApproval, { conversation: 'chat' })
    app.mount(root)
    return { root, unmount: () => app.unmount() }
}

afterEach(() => {
    vi.unstubAllGlobals()
    document.body.replaceChildren()
})

it.each([
    ['确认已执行', 'EXECUTED', '已记录远端操作已执行'],
    ['确认未执行', 'NOT_EXECUTED', '已记录远端操作未执行'],
])('保留待核对操作，刷新后可%s', async (label, outcome, notice) => {
    let unresolved = [unknown]
    const writes: { path: string; body: unknown }[] = []
    vi.stubGlobal('fetch', async (path: string, options: RequestInit) => {
        if (options.method === 'POST') {
            writes.push({ path, body: JSON.parse(String(options.body)) })
            unresolved = []
            return Response.json({ outcome, resolvedAt: '2026-12-10T00:00:00Z' })
        }
        expect(path).toBe(endpoint)
        return Response.json({ approval: null, unresolved })
    })

    const before = mount()
    await vi.waitFor(() => expect(before.root.textContent).toContain('核对外部操作结果'))
    expect(before.root.textContent).toContain('无法确认时保留待核对状态')
    expect(writes).toEqual([])
    before.unmount()

    const refreshed = mount()
    await vi.waitFor(() => expect(refreshed.root.textContent).toContain('github / merge_pull_request'))
    const button = [...refreshed.root.querySelectorAll('button')].find(item => item.textContent === label)!
    button.click()
    button.click()
    await vi.waitFor(() => expect(refreshed.root.textContent).toContain(notice))
    expect(writes).toEqual([{ path: endpoint + '/original-call/resolution', body: { outcome } }])
    expect(refreshed.root.querySelector('button')).toBeNull()
    refreshed.unmount()

    const recorded = mount()
    await nextTick()
    expect(recorded.root.textContent).not.toContain('核对外部操作结果')
    expect(writes).toHaveLength(1)
    recorded.unmount()
})
