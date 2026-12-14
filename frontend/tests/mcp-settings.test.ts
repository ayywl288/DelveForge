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

it('删除成功后忽略旧状态，并在刷新失败时保留删除结果', async () => {
    const fixture = { id: 'fixture', state: 'INVALID_CONFIGURATION', enabled: true,
        connection: null, preset: false, tools: [], discoveredTools: [], reason: null, toolCount: 0 }
    const original = () => new Response(JSON.stringify({ configRevision: 'before', servers: [fixture] }))
    let respondToOldGet: (response: Response) => void = () => {}
    let reads = 0
    vi.stubGlobal('fetch', async (_url: string, options: RequestInit) => {
        if (options.method === 'POST') return new Response(null, { status: 204 })
        reads++
        if (reads === 1) return original()
        if (reads === 2) return new Promise<Response>(resolve => { respondToOldGet = resolve })
        return new Response(null, { status: 503 })
    })
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(true)
    const root = document.createElement('div')
    document.body.append(root)
    const app = createApp(McpSettings)
    app.mount(root)
    try {
        await vi.waitFor(() => expect(root.querySelector('[data-connection="fixture"]')).toBeTruthy())
        window.dispatchEvent(new Event('focus'))
        await vi.waitFor(() => expect(reads).toBe(2))
        const menu = root.querySelector<HTMLElement>('[popover]')!
        menu.hidePopover = vi.fn()
        const remove = [...menu.querySelectorAll('button')].find(button => button.textContent === '删除连接')!
        remove.click()
        await vi.waitFor(() => expect(root.textContent).toContain('无法读取 MCP 连接状态'))
        expect(reads).toBe(3)
        respondToOldGet(original())
        await new Promise(resolve => setTimeout(resolve, 0))
        expect(root.querySelector('[data-connection="fixture"]')).toBeNull()
        expect(root.textContent).toContain('无法读取 MCP 连接状态')
    } finally {
        app.unmount()
        confirm.mockRestore()
    }
})

it('同域连接分别绑定自己的菜单和删除确认，禁用预设保持隐藏', async () => {
    const fixture = (id: string, path: string) => ({ id, state: 'DISABLED', enabled: false,
        connection: { id, url: 'https://fixture.invalid/' + path, authentication: 'NONE' },
        preset: false, tools: [], discoveredTools: [], reason: null, toolCount: 0 })
    const servers = [fixture('fixture', 'first'), fixture('fixture-trigger', 'second'),
        { ...fixture('github-issues', 'issues'), preset: true }]
    const fetch = vi.fn(async () => new Response(JSON.stringify({ configRevision: 'before', servers })))
    vi.stubGlobal('fetch', fetch)
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const root = document.createElement('div')
    document.body.append(root)
    const app = createApp(McpSettings)
    app.mount(root)
    try {
        await vi.waitFor(() => expect(root.querySelectorAll('[data-connection]')).toHaveLength(2))
        const ids = [...root.querySelectorAll('[id]')].map(node => node.id)
        expect(new Set(ids).size).toBe(ids.length)
        for (const [index, server] of servers.slice(0, 2).entries()) {
            const row = root.querySelector('[data-connection="' + server.id + '"]')!
            const target = row.querySelector('[popovertarget]')!.getAttribute('popovertarget')!
            const menu = document.getElementById(target)!
            expect(row.contains(menu)).toBe(true)
            menu.hidePopover = vi.fn()
            const remove = [...menu.querySelectorAll('button')].find(button => button.textContent === '删除连接')!
            remove.click()
            expect(confirm).toHaveBeenNthCalledWith(index + 1,
                '删除以下连接及其本地授权？\n' + server.id + '\n' + server.connection.url)
        }
        expect(fetch).toHaveBeenCalledTimes(1)
    } finally {
        app.unmount()
        confirm.mockRestore()
    }
})

it('添加服务默认自动选择客户端，切换预注册时才手填 Client ID', async () => {
    vi.stubGlobal('fetch', async () => new Response(JSON.stringify({ configRevision: 'snapshot', servers: [] })))
    const root = document.createElement('div')
    document.body.append(root)
    const app = createApp(McpSettings)
    app.mount(root)
    const button = (name: string) => [...root.querySelectorAll('button')].find(item => item.textContent === name)!
    try {
        await vi.waitFor(() => expect(button('添加服务').disabled).toBe(false))
        button('添加服务').click()
        await vi.waitFor(() => expect(button('手动配置连接')).toBeTruthy())
        button('手动配置连接').click()
        await vi.waitFor(() => expect(root.querySelector('option[value="AUTO"]')).toBeTruthy())
        const select = root.querySelector('option[value="AUTO"]')!.closest('select')!
        expect(select.value).toBe('AUTO')
        expect(root.querySelector('#mcp-client-id')).toBeNull()
        select.value = 'PRE_REGISTERED'
        select.dispatchEvent(new Event('change'))
        await vi.waitFor(() => expect(root.querySelector('#mcp-client-id')).toBeTruthy())
        select.value = 'DYNAMIC'
        select.dispatchEvent(new Event('change'))
        await vi.waitFor(() => expect(root.querySelector('#mcp-client-id')).toBeNull())
    } finally {
        app.unmount()
        root.remove()
        vi.unstubAllGlobals()
    }
})
