import { toolStatus, toolTarget, type Entry, type MessageEntry, type ToolActivity } from './activity'

interface WorkSection {
    kind: 'work'
    key: string
    runId?: string | null
    tools: ToolActivity[]
}

// 所有公开文字都留在主线，只合并同一任务连续的工具记录。
export function transcriptSections(entries: Entry[]) {
    const sections: (MessageEntry | WorkSection)[] = []
    let work: WorkSection | undefined
    for (const entry of entries) {
        if (entry.kind === 'message') {
            sections.push(entry)
            work = undefined
            continue
        }
        const runId = entry.runId
        if (!work || work.runId !== runId) {
            work = { kind: 'work', key: 'work-' + entry.key, runId, tools: [] }
            sections.push(work)
        }
        work.tools.push(entry)
    }
    return sections
}

export function batchTitle(rows: ToolActivity[]) {
    const name = rows[0]?.name
    if (name && rows.every(row => row.name === name)) {
        switch (name) {
            case 'Bash': return '运行 ' + rows.length + ' 条命令'
            case 'Read': return '读取 ' + rows.length + ' 次'
            case 'Edit': return '编辑 ' + rows.length + ' 次'
            case 'Write': return '写入 ' + rows.length + ' 次'
            case 'Lookup': return '查询 ' + rows.length + ' 次'
            case 'Preview': return '预览 ' + rows.length + ' 次'
        }
    }
    return rows.length + ' 次工具调用'
}

export function activitySummary(rows: ToolActivity[], projectId: string, runState?: string) {
    let failures = 0, unknown = 0, skipped = 0, gaps = 0
    let unresolved = 0
    let pending: ToolActivity | undefined
    for (const row of rows) {
        const result = row.result
        if (!result) {
            unresolved++
            if (!pending || row.live) pending = row
            continue
        }
        if (result.operationStatus) {
            if (result.operationStatus === 'FAILED') failures++
            continue
        }
        if (result.notStarted) skipped++
        else if (result.exit == null) unknown++
        else if (result.exit !== 0) failures++
        if (result.outputGap) gaps++
    }
    const flags: string[] = []
    if (failures) flags.push(failures + ' 次失败')
    if (unknown) flags.push(unknown + ' 次退出状态未知')
    if (unresolved && (runState === 'BLOCKED' || runState === 'RECONCILING')) flags.push(unresolved + ' 次待核对')
    if (skipped) flags.push(skipped + ' 次未开始')
    if (gaps) flags.push(gaps + ' 次输出有缺口')
    const liveStatus = pending ? toolStatus(pending, runState).label : ''
    const target = pending ? toolTarget(pending, projectId).split('\n')[0] : ''
    return {
        warnings: flags.join(' · '),
        tone: failures ? 'bad' : 'warn',
        current: pending ? [liveStatus, target || pending.name].join(' · ') : '',
    }
}
