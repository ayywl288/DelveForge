import { createApp, nextTick } from 'vue'
import { expect, it, vi } from 'vitest'
import AssistantMarkdown from '../src/workbench/AssistantMarkdown.vue'
import { renderAssistant } from '../src/workbench/markdown'

function rendered(text: string) {
    const root = document.createElement('div')
    root.innerHTML = renderAssistant(text)
    return root
}

it('渲染标题、强调、列表、表格和安全的外部链接', () => {
    const root = rendered(['## 摘要', '**已完成**、*说明*、`inline`', '', '- 苹果', '', '1. 运行',
        '', '| 项 | 值 |', '| --- | --- |', '| A | 1 |', '', '[文档](https://example.org/guide)'].join('\n'))
    for (const tag of ['h2', 'strong', 'em', 'code', 'ul li', 'ol li', 'table td']) expect(root.querySelector(tag)).toBeTruthy()
    const link = root.querySelector('a')!
    expect(link.href).toBe('https://example.org/guide')
    expect(link.rel).toContain('noreferrer')
})

it('保留一次预览答复中的各页完整路径、查询和锚点', () => {
    const origin = 'http://p-1234567890abcdef12345678.localhost:22197'
    const pages = [origin + '/docs/start?lang=zh#intro', origin + '/demo/']
    const root = rendered('[指南](' + pages[0] + ') [演示](' + pages[1] + ')')
    expect(Array.from(root.querySelectorAll('a'), link => link.href)).toEqual(pages)
})

it('HTML 保持为文字，外部图片、危险协议和未闭合围栏不产生外部资源', () => {
    const root = rendered(['<iframe src="https://example.org/frame"></iframe>', '![图示](https://example.org/file)',
        '[本机](file:///test)', '[数据](data:text/plain,hello)', '[不可导航](javascript:void(0))',
        '```unknown', '<b>未闭合'].join('\n\n'))
    expect(root.querySelector('iframe, img, script, object, a, [src]')).toBeNull()
    expect(root.textContent).toContain('图示')
    expect(root.querySelector('pre code')?.textContent).toContain('<b>未闭合')
})

it('高亮代码并复制原始换行和特殊字符', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('navigator', { clipboard: { writeText } })
    const root = document.createElement('div')
    const code = 'const less = a < b\n'
    const app = createApp(AssistantMarkdown, { text: '```js\n' + code + '```' })
    app.mount(root)
    try {
        expect(root.querySelector('pre code .hljs-keyword')).toBeTruthy()
        root.querySelector('button')!.click()
        await Promise.resolve()
        await nextTick()
        expect(writeText).toHaveBeenCalledWith(code)
        expect(root.querySelector('[role=status]')?.textContent).toBe('代码已复制')
    } finally {
        app.unmount()
        vi.unstubAllGlobals()
    }
})

it('只给活跃的裸预览地址生成正文链接，保留参数并跳过代码和已撤销的地址', () => {
    const url = 'http://p-4824cfd29a804080b3a0f9a0.localhost:18205'
    const page = url + '/?id=21&q=test#top'
    const root = document.createElement('div')
    const answer = ['- 首页：' + url + '/', '- 详情：' + page + '。', '[' + url + '](' + url + '/guide)',
        '@' + url, url + '.example.org', 'https://example.org/?q=' + url, '\x60' + page + '\x60', '~~~', page, '~~~'].join('\n')
    root.innerHTML = renderAssistant(answer, new Set([url]))
    expect(Array.from(root.querySelectorAll('a'), a => a.href)).toEqual([url + '/', page, url + '/guide'])
    root.innerHTML = renderAssistant(answer, new Set())
    expect(root.querySelector('a')).toBeNull()
    expect(root.textContent).toContain(page)
})
