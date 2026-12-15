import MarkdownIt from 'markdown-it'
import hljs from 'highlight.js/lib/common'

const markdown = new MarkdownIt({
    html: false,
    linkify: false,
    highlight(code, language) {
        if (!language || !hljs.getLanguage(language)) return ''
        return hljs.highlight(code, { language, ignoreIllegals: true }).value
    },
})

markdown.validateLink = href => {
    if (!/^https?:\/\//i.test(href)) return false
    try {
        const url = new URL(href)
        return Boolean(url.hostname) && !url.username && !url.password
    } catch {
        return false
    }
}

// 模型可生成链接文字，只有用户点击才能发起外部请求。
markdown.renderer.rules.image = (tokens, index) => markdown.utils.escapeHtml(tokens[index]!.content)
markdown.renderer.rules.link_open = (tokens, index, options, _env, renderer) => {
    tokens[index]!.attrSet('target', '_blank')
    tokens[index]!.attrSet('rel', 'noopener noreferrer')
    return renderer.renderToken(tokens, index, options)
}

const renderFence = markdown.renderer.rules.fence!
markdown.renderer.rules.fence = (tokens, index, options, env, renderer) => {
    const language = tokens[index]!.info.trim().split(/\s+/)[0] || '代码'
    const header = '<div class="code-heading"><span>' + markdown.utils.escapeHtml(language)
        + '</span><button type="button" data-copy-code>复制代码</button></div>'
    return '<div class="code-block">' + header + renderFence(tokens, index, options, env, renderer) + '</div>'
}

// 只识别当前对话登记且仍有效的网关。保留普通外链策略，不处理代码或嵌套链接。
const gateway = /^http:\/\/p-[0-9a-f]{24}\.localhost:\d{1,5}(?=[/?#]|$)/
markdown.core.ruler.after('text_join', 'workbench_preview', state => {
    const origins = state.env.previewOrigins as ReadonlySet<string> | undefined
    if (!origins) return
    for (const block of state.tokens) {
        if (block.type !== 'inline' || !block.children) continue
        let linked = false, inactive = false
        block.children = block.children.flatMap(token => {
            if (token.type === 'link_open') {
                linked = true
                const origin = String(token.attrGet('href')).match(gateway)?.[0]
                inactive = !!origin && !origins.has(origin)
                if (inactive) return []
            } else if (token.type === 'link_close') {
                linked = false
                if (inactive) return []
            }
            if (linked || token.type !== 'text' || !token.content.includes('.localhost:')) return [token]
            const parts = []
            let start = 0
            const pattern = /(?<![\w/:?=&@.-])http:\/\/p-[0-9a-f]{24}\.localhost:\d{1,5}(?:[/?#][^\s<>"'【】（）。，、！？；：]*)?(?=$|[\s。，、！？；：）)】])/gu
            for (const match of token.content.matchAll(pattern)) {
                const href = match[0].replace(/[),.;]+$/, '')
                const origin = href.match(gateway)?.[0]
                if (!origin || !origins.has(origin) || !markdown.validateLink(href)) continue
                const label = (s: string) => Object.assign(new state.Token('text', '', 0), { content: s })
                const open = new state.Token('link_open', 'a', 1)
                open.attrSet('href', href)
                parts.push(label(token.content.slice(start, match.index)), open, label(href),
                    new state.Token('link_close', 'a', -1))
                start = match.index + href.length
            }
            token.content = token.content.slice(start)
            return [...parts, token]
        })
    }
})

export function renderAssistant(text: string, previewOrigins?: ReadonlySet<string>): string {
    return markdown.render(text, { previewOrigins })
}
