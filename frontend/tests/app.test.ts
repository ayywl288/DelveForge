import { createApp, nextTick } from 'vue'
import { afterEach, expect, it, vi } from 'vitest'
import App from '../src/App.vue'
import { mockStreams } from './streamFixture'

const projects = [{ id: 'p', name: '本机项目', workcopy: 'D:\\projects\\p', state: 'READY', detail: null }]
const conversations = [{ id: 'c1', title: '第一次调查', project_id: 'p' }, { id: 'c2', title: '后续调整', project_id: 'p' }]
const feed = { messages: [], runs: [{ id: 'r1', state: 'RUNNING', requests: 1, allowance: 5, tokens: 12 }] }
const settings = { model: { adapter: '测试适配器', endpoint: 'https://example.org', requestedModel: 'fixture-model', thinking: 'HIGH' },
    contextWindowTokens: 10000, responseTokens: 500, commandSeconds: 30, defaultRequestLimit: 96 }
const dispose: (() => void)[] = []
afterEach(() => {
    dispose.splice(0).forEach(f => f())
    window.history.replaceState(null, '', '/')
})

async function settle() { for (let i = 0; i < 18; i++) { await Promise.resolve(); await nextTick() } }
function mount(post?: (url: string, body: Record<string, string>) => unknown, narrow = false, currentFeed: object = feed) {
    vi.stubGlobal('matchMedia', () => ({ matches: narrow, addEventListener: vi.fn(), removeEventListener: vi.fn() }))
    HTMLDialogElement.prototype.showModal = function () { this.open = true }
    HTMLDialogElement.prototype.close = function () { this.open = false; this.dispatchEvent(new Event('close')) }
    const fetcher = vi.fn(async (url: string, options?: RequestInit) => {
        if (options?.method === 'POST') {
            const reply = await post?.(url, JSON.parse(String(options.body)))
            return reply instanceof Response ? reply : new Response(JSON.stringify(reply || {}))
        }
        return new Response(JSON.stringify(url.endsWith('/skills/directory') ? { path: 'D:\\data\\user\\skills' }
            : url.endsWith('/models') ? { providers: [], models: [] } : url.endsWith('/settings') ? settings : url.endsWith('/projects') ? projects : url.endsWith('/conversations') ? conversations : currentFeed))
    })
    mockStreams(() => currentFeed)
    vi.stubGlobal('fetch', fetcher)
    const root = document.createElement('div'); document.body.append(root)
    const app = createApp(App); app.mount(root); dispose.push(() => app.unmount())
    return { root, fetcher }
}

async function openSetting(root: HTMLElement, label: string) {
    root.querySelector<HTMLButtonElement>('button[aria-label="设置"]')!.click()
    await settle()
    const category = [...root.querySelectorAll<HTMLButtonElement>('.settings-categories button')]
        .find(button => button.textContent === label)
    expect(category).toBeDefined()
    category!.click()
    await settle()
}

it('刷新只恢复选中的项目和对话，不触发 Run', async () => {
    localStorage.setItem('delveforge.workbench.selection', JSON.stringify(['p', 'c2']))
    const {root, fetcher} = mount(); await settle()
    expect(root.querySelector('h1')?.textContent).toBe('后续调整')
    await openSetting(root, '工作副本')
    expect(root.querySelector('.file-path')?.textContent).toContain('D:\\projects\\p')
    root.querySelector<HTMLButtonElement>('dialog [aria-label="关闭"]')!.click(); await settle()
    const status = root.querySelector<HTMLElement>('.state-chip')!
    expect(status.textContent).toContain('执行中')
    expect(status.tagName).toBe('SPAN')
    expect(status.tabIndex).toBe(-1)
    status.click(); await settle()
    expect(root.querySelector('dialog')).toBeNull()
    await openSetting(root, '模型与用量')
    const details = root.querySelector('dialog')!.textContent
    expect(details).toContain('每个项目 1 个，工作台最多 2 个')
    expect(details).toContain('fixture-model')
    expect(details).toContain('已报告用量12 tokens')
    expect(fetcher.mock.calls.every(([, options]) => options?.method === 'GET')).toBe(true)
})

it('工作副本面板向所选项目请求打开目录，并呈现操作错误', async () => {
    const { root, fetcher } = mount(() => { throw Error('无法打开文件夹') })
    await settle()
    await openSetting(root, '工作副本')
    root.querySelector<HTMLButtonElement>('dialog .button-row .primary')!.click(); await settle()
    expect(fetcher).toHaveBeenCalledWith('/api/workbench/projects/p/open', expect.objectContaining({ method: 'POST' }))
    expect(root.querySelector('dialog [role=alert]')?.textContent).toContain('无法打开文件夹')
})

async function openImport(root: HTMLElement) {
    root.querySelector<HTMLButtonElement>('.new-project')!.click()
    await nextTick()
    root.querySelectorAll<HTMLInputElement>('.project-mode input')[1]!.click()
    await nextTick()
    return root.querySelector<HTMLFormElement>('.editor-form')!
}

it('选文件夹仅填入完整路径与项目名，显式提交才创建工作副本', async () => {
    const source = 'D:\\开发\\课设 项目'
    const operations: { url: string; body: Record<string, string> }[] = []
    const { root } = mount((url, body) => {
        operations.push({ url, body })
        return url.endsWith('/choose-folder') ? { path: source } : { id: 'new-id' }
    })
    await settle()
    const form = await openImport(root)
    form.querySelector<HTMLButtonElement>('.folder-selection button')!.click()
    await settle()
    expect(form.querySelector('.selected-source')?.textContent).toBe(source)
    expect(form.querySelector<HTMLInputElement>('input[maxlength]')?.value).toBe('课设 项目')
    expect(operations.map(op => op.url)).toEqual(['/api/workbench/projects/choose-folder'])
    form.dispatchEvent(new Event('submit'))
    await settle()
    expect(operations.filter(op => op.url === '/api/workbench/projects'))
        .toEqual([{ url: '/api/workbench/projects', body: { name: '课设 项目', source } }])
})

const nestedImportError = '源目录含嵌套 Git 仓库：data/archive/.git。请选择干净的源码目录'
function importFailure() {
    return new Response(JSON.stringify({ message: nestedImportError }), { status: 400 })
}

it('导入失败只在表单内显示，关闭清除，重新打开后仍可导入', async () => {
    let creates = 0
    const { root } = mount(url => {
        if (url.endsWith('/choose-folder')) return { path: 'D:/来源' }
        if (url.endsWith('/projects') && ++creates === 1) return importFailure()
        return { id: 'p' }
    })
    await settle()
    const form = await openImport(root)
    form.querySelector<HTMLButtonElement>('.folder-selection button')!.click()
    await settle()
    form.dispatchEvent(new Event('submit'))
    await vi.waitFor(() => expect(form.querySelector('[role=alert]')?.textContent).toBe(nestedImportError))
    expect(form.querySelector('.selected-source')?.textContent).toBe('D:/来源')
    expect(form.querySelector<HTMLInputElement>('input[maxlength]')?.value).toBe('来源')
    expect(root.textContent?.split(nestedImportError)).toHaveLength(2)
    form.querySelector<HTMLButtonElement>('.form-actions button')!.click()
    await settle()
    expect(root.textContent).not.toContain(nestedImportError)
    const retry = await openImport(root)
    expect(retry.querySelector('[role=alert]')).toBeNull()
    retry.querySelector<HTMLButtonElement>('.folder-selection button')!.click()
    await settle()
    retry.dispatchEvent(new Event('submit'))
    await vi.waitFor(() => expect(root.querySelector('.editor-form')).toBeNull())
    expect(creates).toBe(2)
    expect(root.textContent).not.toContain(nestedImportError)
})

it('关闭导入表单时未返回的失败不会出现在背景或新表单', async () => {
    let rejectCreation!: (response: Response) => void
    const delayed = new Promise<Response>(resolve => { rejectCreation = resolve })
    const { root, fetcher } = mount(url => url.endsWith('/choose-folder') ? { path: 'D:/来源' } : delayed)
    await settle()
    const form = await openImport(root)
    form.querySelector<HTMLButtonElement>('.folder-selection button')!.click()
    await settle()
    form.dispatchEvent(new Event('submit'))
    await vi.waitFor(() => expect(fetcher.mock.calls.some(([url, opt]) =>
        url.endsWith('/projects') && opt?.method === 'POST')).toBe(true))
    root.querySelector<HTMLButtonElement>('dialog button[aria-label="关闭"]')!.click()
    await settle()
    expect(root.querySelector('.editor-form')).toBeNull()
    const reopened = await openImport(root)
    rejectCreation(importFailure())
    await settle()
    expect(reopened.querySelector('[role=alert]')).toBeNull()
    expect(root.textContent).not.toContain(nestedImportError)
})

it('取消文件夹选择保留先前的路径和自定义项目名，换选也不覆盖自定义项目名', async () => {
    const paths = [null, 'D:\\甲', null, 'D:\\乙']
    const { root, fetcher } = mount(() => ({ path: paths.shift() }))
    await settle()
    const form = await openImport(root)
    const pick = form.querySelector<HTMLButtonElement>('.folder-selection button')!
    pick.click(); await settle()
    expect(form.querySelector('.selected-source')).toBeNull()
    expect(form.querySelector<HTMLButtonElement>('.primary')?.disabled).toBe(true)
    pick.click(); await settle()
    const name = form.querySelector<HTMLInputElement>('input[maxlength]')!
    name.value = '我的名字'; name.dispatchEvent(new Event('input'))
    pick.click(); await settle()
    expect(form.querySelector('.selected-source')?.textContent).toBe('D:\\甲')
    pick.click(); await settle()
    expect(name.value).toBe('我的名字')
    expect(form.querySelector('.selected-source')?.textContent).toBe('D:\\乙')
    expect(fetcher.mock.calls.filter(([url, opt]) => opt?.method === 'POST' && !url.endsWith('/choose-folder'))).toHaveLength(0)
})

it('切换到手动输入后，迟到的选择结果不会覆盖路径或卡住表单', async () => {
    let respond!: (value: { path: string }) => void
    const delayed = new Promise<{ path: string }>(resolve => { respond = resolve })
    const { root, fetcher } = mount(url => url.endsWith('/choose-folder') ? delayed : { id: 'new' })
    await settle()
    const form = await openImport(root)
    form.querySelector<HTMLButtonElement>('.folder-selection button')!.click()
    await settle()
    form.querySelector<HTMLButtonElement>('.manual-source')!.click()
    await settle()
    const source = form.querySelector<HTMLInputElement>('input[aria-label="本机源目录"]')!
    source.value = 'D:/手动源'
    source.dispatchEvent(new Event('input'))
    respond({ path: 'D:/上次选择' })
    await settle()
    expect(source.value).toBe('D:/手动源')
    expect(fetcher.mock.calls.find(([url]) => url.endsWith('/choose-folder'))?.[1]?.signal?.aborted).toBe(true)
})

it('本机选择器不可用时可以用路径导入，空项目仍可独立创建', async () => {
    const operations: Record<string, string>[] = []
    const { root } = mount((url, body) => {
        if (url.endsWith('/choose-folder')) throw Error('桌面不可用')
        if (url.endsWith('/projects')) operations.push(body)
        return { id: 'new-id' }
    })
    await settle()
    const form = await openImport(root)
    form.querySelector<HTMLButtonElement>('.folder-selection button')!.click()
    await settle()
    expect(form.querySelector('[role=alert]')?.textContent).toContain('手动输入')
    const source = form.querySelector<HTMLInputElement>('.manual-path input')!
    source.value = 'D:\\备选'; source.dispatchEvent(new Event('input'))
    const name = form.querySelector<HTMLInputElement>('input[maxlength]')!
    name.value = '新项目'; name.dispatchEvent(new Event('input'))
    form.dispatchEvent(new Event('submit'))
    await vi.waitFor(() => expect(root.querySelector('dialog')).toBeNull())
    root.querySelector<HTMLButtonElement>('.new-project')!.click(); await nextTick()
    const empty = root.querySelector<HTMLFormElement>('.editor-form')!
    const emptyName = empty.querySelector<HTMLInputElement>('input[maxlength]')!
    emptyName.value = '空项目'; emptyName.dispatchEvent(new Event('input')); await nextTick()
    empty.dispatchEvent(new Event('submit')); await settle()
    expect(operations).toEqual([{ name: '新项目', source: 'D:\\备选' }, { name: '空项目', source: null }])
})

it('活动 Run 中仍可发送纠正，网络应答丢失后用相同消息 ID 重试', async () => {
    const ids: string[] = []
    const {root} = mount((url,body) => {
        expect(url).toMatch(/conversations\/c1\/messages$/)
        ids.push(body.requestId)
        if (ids.length === 1) throw Error('应答丢失')
        return {sequence: 7, runId: 'r1', newlyStarted: false}
    })
    await settle()
    expect(root.querySelector('label[for=task]')?.textContent).toContain('纠正')
    const field = root.querySelector('textarea')!
    field.value = '保留现有接口'; field.dispatchEvent(new Event('input')); await nextTick()
    root.querySelector('.composer')!.dispatchEvent(new Event('submit')); await settle()
    expect(field.value).toBe('保留现有接口')
    root.querySelector<HTMLButtonElement>('.ack button')!.click(); await settle()
    expect(ids.length).toBe(2); expect(ids[1]).toEqual(ids[0])
    expect(field.value).toBe(''); expect(root.textContent).not.toContain('消息已保存')
})

it('项目内切换对话保留各自草稿，并关闭移动导航', async () => {
    const {root} = mount(undefined, true); await settle()
    const field = root.querySelector('textarea')!
    field.value = '只在调查里'; field.dispatchEvent(new Event('input')); await nextTick()
    const toggle = root.querySelector<HTMLButtonElement>('.nav-toggle')!
    toggle.click(); await nextTick()
    expect(toggle.getAttribute('aria-expanded')).toBe('true')
    root.querySelectorAll<HTMLButtonElement>('dialog .conversation-node')[1]!.click(); await settle()
    expect(root.querySelector('textarea')?.value).toBe('')
    expect(toggle.getAttribute('aria-expanded')).toBe('false')
    toggle.click(); await nextTick()
    root.querySelectorAll<HTMLButtonElement>('dialog .conversation-node')[0]!.click(); await settle()
    expect(root.querySelector('textarea')?.value).toBe('只在调查里')
})

it.each([
    ['p', '等待本项目的前一项任务', true],
    ['other', '等待空闲执行名额', false],
])('排队原因和跳转限定在本项目 %s', async (projectId, reason, canJump) => {
    localStorage.setItem('delveforge.workbench.selection', JSON.stringify(['p', 'c2']))
    const { root, fetcher } = mount(undefined, false, {
        messages: [], runs: [{ ...feed.runs[0], state: 'QUEUED' }],
        foregrounds: [{ projectId, conversationId: 'c1', runId: 'other-run', state: 'RUNNING' }],
    })
    await settle()
    expect(root.textContent).toContain(reason)
    const actions = [...root.querySelectorAll<HTMLButtonElement>('.run-action button')]
    expect(actions.some(button => button.textContent === '回到该对话')).toBe(canJump)
    const cancel = actions.find(button => button.textContent === '取消排队')
    expect(cancel?.disabled).toBe(false)
    cancel!.click()
    await settle()
    expect(fetcher.mock.calls.some(([url, options]) => url.endsWith('/runs/r1/cancel-queue') && options?.method === 'POST')).toBe(true)
})

it('Skills 设置分别展示两处实际目录，打开项目目录只传项目标识', async () => {
    const { root, fetcher } = mount()
    await settle()
    await openSetting(root, 'Skills')
    const content = root.querySelector('.settings-content')!
    expect(content.textContent).toContain('D:\\data\\user\\skills')
    expect(content.textContent).toContain('D:\\projects\\p\\.agents\\skills')
    expect(content.textContent).toContain('review/SKILL.md')
    content.querySelector<HTMLButtonElement>('[aria-label="打开当前项目目录"]')!.click()
    await settle()
    expect(content.querySelector('[role=status]')?.textContent).toContain('已请求打开目录')
    expect(fetcher.mock.calls.at(-1)?.[0]).toBe('/api/workbench/projects/p/skills/directory/open')
})

it('仅在模型请求在途时提示等待，停止与补充分开，设置移入侧栏', async () => {
    const { root } = mount(undefined, false, { messages: [], runs: [{ ...feed.runs[0], waitingForModel: true }] })
    await settle()
    expect(root.querySelector('.compose-region .reply-wait')?.textContent).toContain('等待模型回复')
    expect(root.querySelector('.composer-tools')?.lastElementChild?.getAttribute('aria-label')).toBe('停止任务')
    expect(root.querySelector('[aria-label="发送补充"]')).toBeTruthy()
    expect(root.querySelector('.rail .nav-bottom')?.textContent).toContain('设置')
    expect(root.querySelector('.top-actions [aria-label="设置"]')).toBeNull()
})

it('非额度暂停只展示原因，保留继续入口', async () => {
    const { root } = mount(undefined, false, { messages: [], runs: [{ ...feed.runs[0], state: 'PAUSED', detail: '请检查配置' }] })
    await settle()
    expect(root.querySelector('.run-reason')?.textContent).toContain('请检查配置')
    expect(root.querySelector('.resume-limit')).toBeNull()
    expect(root.textContent).toContain('继续此对话')
})

it('自选工作区和导入源分开提交，不覆盖项目名', async () => {
    const paths = ['D:\\来源', 'E:\\副本']
    const { root, fetcher } = mount(url => url.includes('/choose-folder') ? { path: paths.shift() } : { id: 'new' })
    await settle()
    const form = await openImport(root)
    for (const picker of form.querySelectorAll<HTMLButtonElement>('.folder-selection button')) {
        picker.click()
        await settle()
    }
    form.dispatchEvent(new Event('submit'))
    await settle()
    const sent = fetcher.mock.calls.find(([url, options]) => url.endsWith('/projects') && options?.method === 'POST')
    expect(JSON.parse(String(sent?.[1]?.body))).toEqual({ name: '来源', source: 'D:\\来源', workspace: 'E:\\副本' })
})
