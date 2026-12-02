import type { Conversation, Feed, Message, Project } from './api'

interface Navigation {
    projects?: Project[]
    conversations?: Conversation[]
}

export type Snapshot = Feed & Navigation
export type Update = Partial<Feed> & Navigation & {
    removedActiveToolIds?: string[]
    catalogChanged?: boolean
    environmentChanged?: boolean
}

export function messageKey(message: Message) {
    return message.messageId ?? (message.role === 'pending' ? 'input:' : 'record:') + message.seq
}

function compareMessages(a: Message, b: Message) {
    if (a.recorded_at !== b.recorded_at) return a.recorded_at < b.recorded_at ? -1 : 1
    return a.seq - b.seq
}

/** 每个快照创建自己的索引。只有消息批次改变历史数组；输出帧只替换对应工具的预览。 */
export function reconcile(feed: Feed) {
    const index = new Map(feed.messages.map((message, i) => [messageKey(message), i]))
    function upsertMessage(message: Message) {
        const id = messageKey(message), previous = index.get(id)
        const rows = feed.messages
        if (previous !== undefined) {
            if (rows[previous]!.role !== 'pending' && message.role === 'pending') return
            if (compareMessages(rows[previous]!, message) === 0) {
                rows[previous] = message
                return
            }
            rows.splice(previous, 1)
        }
        let at = rows.length
        while (at > 0 && compareMessages(rows[at - 1]!, message) > 0) at--
        rows.splice(at, 0, message)
        for (let i = Math.min(previous ?? at, at); i < rows.length; i++) index.set(messageKey(rows[i]!), i)
    }
    return (update: Update) => {
        update.messages?.forEach(upsertMessage)
        for (const run of update.runs ?? []) {
            const i = feed.runs.findIndex(old => old.id === run.id)
            if (i >= 0) Object.assign(feed.runs[i]!, run)
            else {
                const at = feed.runs.findIndex(old => (old.started_at ?? '') < (run.started_at ?? ''))
                feed.runs.splice(at < 0 ? feed.runs.length : at, 0, run)
            }
        }
        if (update.activeTools || update.removedActiveToolIds) {
            feed.activeTools ??= []
            for (const id of update.removedActiveToolIds ?? []) {
                const at = feed.activeTools.findIndex(tool => tool.id === id)
                if (at >= 0) feed.activeTools.splice(at, 1)
            }
            for (const tool of update.activeTools ?? []) {
                const current = feed.activeTools.find(old => old.id === tool.id)
                if (current) Object.assign(current, tool)
                else feed.activeTools.push(tool)
            }
        }
        if (update.foregrounds) feed.foregrounds = update.foregrounds
        if ('model' in update) feed.model = update.model
        if ('modelInfo' in update) feed.modelInfo = update.modelInfo
        if ('activePreviewRouteIds' in update) feed.activePreviewRouteIds = update.activePreviewRouteIds
    }
}

export function subscribe(conversation: string, snapshot: (value: Snapshot) => void,
    update: (value: Update) => void, interrupted: () => void) {
    let current: EventSource | undefined
    let timer: ReturnType<typeof setTimeout> | undefined
    let closed = false, delay = 500
    function connect() {
        if (closed) return
        const source = new EventSource('/api/workbench/conversations/' + encodeURIComponent(conversation) + '/events')
        current = source
        let initialized = false
        function retry() {
            if (current !== source) return
            current = undefined
            source.close()
            interrupted()
            timer = setTimeout(connect, delay)
            delay = Math.min(10000, delay * 2)
        }
        source.addEventListener('snapshot', event => {
            if (current !== source) return
            try {
                const next: Snapshot = JSON.parse(event.data)
                if (initialized || !Array.isArray(next.messages) || !Array.isArray(next.runs)) return retry()
                snapshot(next)
                initialized = true
                delay = 500
            } catch { retry() }
        })
        source.addEventListener('update', event => {
            if (current !== source) return
            if (!initialized) return retry()
            try { update(JSON.parse(event.data)) } catch { retry() }
        })
        source.onerror = retry
    }
    connect()
    return () => {
        closed = true
        clearTimeout(timer)
        const source = current
        current = undefined
        source?.close()
    }
}
