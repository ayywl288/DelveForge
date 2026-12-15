import { messageKey } from './conversationStream'
import { previews, proposedTools, receipt, type ActiveTool, type Feed, type Message, type Receipt } from './api'

export interface ToolActivity {
    key: string
    kind: 'tool'
    name: string
    arguments: string
    values: Record<string, unknown>
    result?: Receipt
    previewState?: PreviewState
    live?: ActiveTool
    runId?: string | null
}
export interface MessageEntry {
    kind: 'message'
    key: string
    message: Message
    previewOrigins?: ReadonlySet<string>
    accompaniesTools: boolean
}
export type Entry = ToolActivity | MessageEntry

function argumentsOf(raw: string): Record<string, unknown> {
    try {
        const value = JSON.parse(raw)
        return value && typeof value === 'object' && !Array.isArray(value) ? value : {}
    } catch { return {} }
}

// 回执匹配此前同一 Run 的提议。提供方可在后续轮次重复使用调用 ID。
export function timeline(feed: Feed, presentation = previewPresentation(feed.messages, feed.activePreviewRouteIds)): Entry[] {
    const entries: Entry[] = []
    const proposals = new Map<string, ToolActivity>()
    const waiting = new Map<string, ToolActivity[]>()
    const live = new Map((feed.activeTools ?? []).map(tool =>
        [JSON.stringify([tool.run_id, tool.assistant_seq, tool.provider_id]), tool]))
    for (const m of feed.messages) {
        if (m.role === 'tool') {
            const result = receipt(m)
            const queue = waiting.get(JSON.stringify([m.run_id, m.provider_id]))
            const activity = m.assistant_seq == null ? queue?.[0]
                : proposals.get(JSON.stringify([m.run_id, m.assistant_seq, m.provider_id]))
            if (activity) {
                activity.result = result
                const at = queue?.indexOf(activity) ?? -1
                if (queue && at >= 0) queue.splice(at, 1)
            } else {
                entries.push({ kind: 'tool', key: 'receipt-' + m.seq, name: m.tool_name || '工具',
                    runId: m.run_id, values: {}, arguments: '', result })
            }
            continue
        }
        const calls = proposedTools(m)
        if (m.text) {
            entries.push({ kind: 'message', key: messageKey(m), message: m, previewOrigins: presentation.origins,
                accompaniesTools: m.role === 'assistant' && calls.length > 0 })
        }
        for (const call of calls) {
            const key = JSON.stringify([m.run_id, m.seq, call.id])
            const row: ToolActivity = { kind: 'tool', key, name: call.name, arguments: call.arguments,
                values: argumentsOf(call.arguments), live: live.get(key), runId: m.run_id }
            proposals.set(key, row)
            live.delete(key)
            const lookup = JSON.stringify([m.run_id, call.id])
            if (!waiting.has(lookup)) waiting.set(lookup, [])
            waiting.get(lookup)!.push(row)
            entries.push(row)
        }
    }
    for (const tool of live.values()) {
        entries.push({ kind: 'tool', key: tool.id, name: tool.name, runId: tool.run_id,
            arguments: '', values: {}, live: tool })
    }
    for (const entry of entries) {
        if (entry.kind === 'tool') {
            const urls = toolPreviews(entry.name, entry.result)
            if (entry.name === 'Preview' && urls[0]) entry.previewState = presentation.hidden.get(urls[0])
        }
    }
    return entries
}

export function toolStatus(row: ToolActivity, state?: string) {
    const r = row.result
    if (r) {
        if (r.operationStatus) {
            return r.operationStatus === 'SUCCEEDED' ? { label: '已完成', tone: 'good' } : { label: '操作失败', tone: 'bad' }
        }
        if (r.notStarted) return { label: '未开始', tone: 'muted' }
        if (r.exit == null) return { label: '退出状态未知', tone: 'warn' }
        return r.exit === 0 ? { label: '已完成', tone: 'good' } : { label: '退出码 ' + r.exit, tone: 'bad' }
    }
    if (state === 'BLOCKED' || state === 'RECONCILING') return { label: '待核对', tone: 'warn' }
    if (state === 'STOPPING') return { label: '正在停止', tone: 'warn' }
    if (row.live) return { label: row.live.frames.length ? '执行中' : '已准入', tone: 'active' }
    return { label: '已提议', tone: 'muted' }
}

export function projectRelativePath(path: string, projectId: string) {
    const root = '/projects/' + projectId
    if (!projectId || (path !== root && !path.startsWith(root + '/'))) return path
    const relative = path.slice(root.length).replace(/^\/+/, '')
    if (relative.split('/').includes('..')) return path
    return relative || '.'
}

export function toolTarget(row: ToolActivity, projectId: string) {
    if (row.name === 'SearchSkills') {
        return String(row.values.query || '浏览目录') + (row.values.offset ? ' · ' + row.values.offset : '')
    }
    if (row.name === 'Lookup') {
        return [row.values.kind, row.values.ref].filter(value => typeof value === 'string').join(' · ')
    }
    if (row.name === 'Preview') {
        const value = row.result?.operationStatus === 'SUCCEEDED' ? row.result.value : undefined
        const port = row.values.port ?? value?.port
        if (typeof row.values.revoke === 'string' || value?.action === 'revoke') {
            return typeof port === 'number' ? '撤销端口 ' + port : '撤销预览'
        }
        return typeof port === 'number' ? '登记端口 ' + port : ''
    }
    if (row.name !== 'Bash') {
        return typeof row.values.path === 'string' ? projectRelativePath(row.values.path, projectId) : ''
    }
    const command = row.values.command
    if (typeof command !== 'string') return ''
    // Bash 本就在项目根目录启动。只简写开头可明确识别的 cd，原命令完整保存在回执详情。
    const cd = /^[ \t]*cd[ \t]+(?:--[ \t]+)?("[^"$`\\\r\n]*"|'[^'\r\n]*'|[\p{L}\p{N}._/@+-]+)[ \t]*(?:(&&)[ \t]*|$)/u.exec(command)
    if (!cd) return command
    const operand = cd[1]!
    const quoted = operand.startsWith('"') || operand.startsWith("'")
    const path = quoted ? operand.slice(1, -1) : operand
    const local = projectRelativePath(path, projectId)
    if (local === path) return command
    const rest = command.slice(cd[0].length)
    if (local === '.' && cd[2] && rest.trim()) return rest.trimStart()
    const relative = local.startsWith('-') ? './' + local : local
    const display = quoted ? operand[0] + relative + operand[0] : relative
    return 'cd ' + display + (cd[2] ? ' && ' + rest : '')
}

export function recordedChanges(entries: Entry[]) {
    return entries.filter((row): row is ToolActivity => row.kind === 'tool' && ['Edit','Write'].includes(row.name)
        && !row.result?.operationStatus && row.result?.exit === 0 && !row.result.notStarted
        && typeof row.values.path === 'string')
}

function toolPreviews(name: string | null, result?: Receipt) {
    if (!result?.operationStatus) return previews(result?.stdout ?? '')
    const url = result.value?.url
    if (name !== 'Preview' || result.operationStatus !== 'SUCCEEDED' || result.value?.action === 'revoke'
        || typeof url !== 'string') return []
    const origin = previews(url)[0]
    if (!origin || (url !== origin && url !== origin + '/')) return []
    const port = Number(origin.slice(origin.lastIndexOf(':') + 1))
    return port > 0 && port <= 65535 ? [origin] : []
}

type PreviewState = 'revoked' | 'inactive' | 'unknown'

// 原生预览的历史地址始终可查。只有同一对话的当前路由可以提升为快捷入口。
export function previewPresentation(messages: Message[], activePreviewRouteIds?: string[] | null) {
    const active = activePreviewRouteIds == null ? undefined : new Set(activePreviewRouteIds)
    const registered = new Map<string, string>()
    const hidden = new Map<string, PreviewState>()
    const mentioned = messages.flatMap(m => {
        if (m.role !== 'tool') return m.role === 'assistant' ? previews(m.text) : []
        const result = receipt(m)
        if (!result?.operationStatus) return previews(m.text)
        const links = toolPreviews(m.tool_name, result)
        if (m.tool_name !== 'Preview' || result.operationStatus !== 'SUCCEEDED') return links
        const value = result.value
        const id = value?.routeId
        const url = links[0]
        if (url) {
            if (typeof id === 'string') registered.set(id, url)
            if (!active || typeof id !== 'string') hidden.set(url, 'unknown')
            else if (!active.has(id)) hidden.set(url, 'inactive')
        } else if (value?.action === 'revoke' && typeof id === 'string') {
            const original = registered.get(id)
            if (original) hidden.set(original, 'revoked')
        }
        return links
    })
    const origins = new Set([...registered.values()].filter(url => !hidden.has(url)))
    return { hidden, origins, links: [...new Set(mentioned.reverse())].filter(url => !hidden.has(url)) }
}
