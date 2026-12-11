import { createApp } from 'vue'
import { expect, it, vi } from 'vitest'
import McpSettings from '../src/workbench/McpSettings.vue'

it.each(['INVALID_CONFIGURATION', 'NOT_AUTHORIZED', 'NETWORK_FAILURE', 'DISABLED', 'READY'])(
    '通过更多菜单确认删除 %s 连接', async state => {
        const row = { id: 'fixture', state, enabled: true, connection: null, preset: false, tools: [],
            discoveredTools: [], reason: null, toolCount: 0 }
        const requests: RequestInit[] = []
        vi.stubGlobal('fetch', async (url: string, options: RequestInit) => {
            if (url === '/api/workbench/mcp/connections/fixture/remove') {
                requests.push(options)
                return new Response(null, { status: 204 })
            }
            expect(url).toBe('/api/workbench/mcp')
            return new Response(JSON.stringify({ configRevision: 'snapshot', servers: requests.length ? [] : [row] }))
        })
        const confirm = vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true)
        const root = document.createElement('div')
        document.body.append(root)
        const app = createApp(McpSettings)
        app.mount(root)
        try {
            await vi.waitFor(() => expect(root.querySelector('[aria-label="更多操作 fixture"]')).toBeTruthy())
            const menu = root.querySelector<HTMLElement>('[popover]')!
            menu.hidePopover = vi.fn()
            const remove = [...menu.querySelectorAll('button')].find(button => button.textContent === '删除连接')!
            remove.click()
            expect(requests).toHaveLength(0)
            remove.click()
            await vi.waitFor(() => expect(root.querySelector('[aria-label="更多操作 fixture"]')).toBeNull())
            expect(confirm).toHaveBeenCalledTimes(2)
            expect(requests).toHaveLength(1)
            expect(requests[0].method).toBe('POST')
            expect(JSON.parse(String(requests[0].body))).toEqual({ revision: 'snapshot' })
        } finally {
            app.unmount()
            confirm.mockRestore()
        }
    })
