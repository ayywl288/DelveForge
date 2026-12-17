export interface Project { id: string; name: string; workcopy: string | null; state: string; detail: string | null }
export interface Conversation { id: string; title: string; project_id: string }
export interface Run { waitingForModel?: boolean; id: string; started_at?: string; state: string; detail: string | null; requests: number; allowance: number; tokens: number }
export interface SelectedSkill { id: string; name: string; scope: string }
export interface SkillStatus {
    skills: CatalogSkill[]
    diagnostics: { id: string; detail: string }[]
}
export interface CatalogSkill extends SelectedSkill { description: string; path: string }
export interface Message { requestId?: string | null; messageId?: string; assistant_seq?: number | null; selectedSkills?: SelectedSkill[]; seq: number; run_id?: string | null; role: string; text: string | null; calls: string; tool_name: string | null; provider_id: string | null; recorded_at: string }
export interface ActiveTool {
    id: string; run_id: string; assistant_seq: number; provider_id: string; name: string
    frames: { channel: string; text: string }[]
}
export interface Foreground { projectId: string; conversationId: string; state: string }
export interface ModelChoice { provider: string; model: string; effort: string }
export interface CatalogModel { provider: string; id: string; name: string; efforts: string[]; window: number;
    input: number; output: number; reasoning: boolean; version?: string; compatibility: string; verifiedEfforts: string[]; rejectedEfforts: string[] }
export interface Provider { id: string; name: string; presets: string[]; preset: string; workspace: string;
    configured: boolean; saved: boolean }
export interface ModelCatalog { providers: Provider[]; models: CatalogModel[] }
export const effortLabel: Record<string, string> = { default: '默认', off: '无额外推理', on: '开启', minimal: '最低',
    low: '低', medium: '中', high: '高', xhigh: '极高', max: '最高' }
export interface Feed { model?: ModelChoice; modelInfo?: Pick<RuntimeSettings, 'model' | 'contextWindowTokens' | 'responseTokens'> | null; messages: Message[]; runs: Run[]; activePreviewRouteIds?: string[] | null; activeTools?: ActiveTool[]; foregrounds?: Foreground[] }
export interface Ack { requestId?: string; messageId?: string | null; sequence: number; runId: string | null; newlyStarted: boolean }
export interface RuntimeSettings {
    model: { adapter: string; endpoint: string; requestedModel: string; thinking: string }
    defaultRequestLimit: number
    contextWindowTokens: number
    responseTokens: number
    maxConcurrentRuns?: number
    commandSeconds: number
}
export interface OutputPage { chunks: { channel: string; base64: string }[]; bytes: number; next: number; gap: boolean }
interface ProcessReceipt {
    invocation?: string
    operationStatus?: never
    stdout?: string
    stderr?: string
    exit?: number | null
    capturedBytes?: number
    displayTruncated?: boolean
    outputGap?: boolean
    detail?: string
    notStarted?: boolean
}
interface HostReceipt {
    invocation: string
    operationStatus: 'SUCCEEDED' | 'FAILED'
    value?: Record<string, unknown>
    detail?: string
}
export type Receipt = ProcessReceipt | HostReceipt

export class HttpError extends Error {
    readonly status: number
    constructor(status: number, message: string) {
        super(message)
        this.status = status
    }
}

class TransportError extends Error {}

export function isTransportError(failure: unknown): boolean {
    return failure instanceof TransportError
        || failure instanceof HttpError && (failure.status === 408 || failure.status >= 500)
}

const approvalSession = globalThis.crypto?.randomUUID?.()
const approvalSessionHeader = 'X-Workbench-Session'

export function endMcpApprovalSession() {
    if (approvalSession) {
        void fetch('/api/workbench/mcp/session/end', {
            method: 'POST', headers: { [approvalSessionHeader]: approvalSession }, keepalive: true,
        }).catch(() => { /* 宿主也会使未显式结束的会话到期。 */ })
    }
}

export async function request<T>(path: string, body?: unknown, signal?: AbortSignal): Promise<T> {
    const sessionRequest = /^\/conversations\/[^/]+\/(?:messages|continue|external-approval|mcp-session)(?:\/|$)/
        .test(path)
    const options: RequestInit = body === undefined ? { method: 'GET' } : {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
    }
    if (signal) options.signal = signal
    if (sessionRequest && approvalSession) {
        options.headers = { ...options.headers, [approvalSessionHeader]: approvalSession }
    }
    let response: Response | undefined, text: string
    try {
        response = await fetch('/api/workbench' + path, options)
        text = await response.text()
    } catch (failure) {
        if (response && !response.ok) throw new HttpError(response.status, '请求失败（' + response.status + '）')
        throw new TransportError(failure instanceof Error ? failure.message : String(failure))
    }
    if (!response.ok) {
        let reason = '请求失败（' + response.status + '）'
        try { reason = JSON.parse(text).message || reason } catch { /* 非 JSON 错误保留 HTTP 状态。 */ }
        throw new HttpError(response.status, reason)
    }
    return text ? JSON.parse(text) as T : undefined as T
}

export function receipt(message: Message): Receipt {
    try { return JSON.parse(message.text || '{}') as Receipt } catch { return {} }
}

export function proposedTools(message: Message): { id: string; name: string; arguments: string }[] {
    try {
        const calls: unknown = JSON.parse(message.calls || '[]')
        return Array.isArray(calls) ? calls.filter(call => call && typeof call.id === 'string'
            && typeof call.name === 'string' && typeof call.arguments === 'string') : []
    } catch { return [] }
}

export function previews(text: string | null): string[] {
    return [...new Set(text?.match(/http:\/\/p-[0-9a-f]{24}\.localhost:\d{1,5}/g) || [])]
}

export const stateText: Record<string, string> = {
    QUEUED: '排队中', RUNNING: '执行中', STOPPING: '正在停止', RECONCILING: '核对前台执行中', BLOCKED: '需要核对',
    PAUSED: '已暂停', COMPLETED: '已完成', STOPPED: '已停止', FAILED: '失败',
}
