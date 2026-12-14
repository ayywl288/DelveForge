<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { request } from './api'

interface Approval {
    callId: string
    runId: string
    action: {
        server: string
        tool: string
        arguments: string
        review: { head: string; baseline: string; diffSha256: string; checks: string[] } | null
    }
}

interface SessionAccess {
    server: string
    toolCount: number
    expiresAt: string
}

type Outcome = 'EXECUTED' | 'NOT_EXECUTED'

const props = defineProps<{ conversation: string; run?: string }>()
const emit = defineEmits<{ waiting: [value: boolean] }>()
const approval = ref<Approval>()
const unresolved = ref<Approval[]>([])
const sessionAllowed = ref(false)
const sessions = ref<SessionAccess[]>([])
const busy = ref(false), error = ref('')
const notice = ref('')
const path = '/conversations/' + encodeURIComponent(props.conversation) + '/external-approval'
let mounted = true

onMounted(async () => {
    try {
        const status = await request<{
            approval: Approval | null; unresolved: Approval[]; sessionAllowed: boolean; sessions: SessionAccess[]
        }>(path)
        if (!mounted) return
        unresolved.value = status.unresolved ?? []
        sessionAllowed.value = status.sessionAllowed === true
        sessions.value = status.sessions ?? []
        const current = status.approval
        if (current && current.runId === props.run) {
            approval.value = current
            emit('waiting', true)
        }
    } catch {
        if (mounted) error.value = '无法加载外部操作状态'
    }
})
onUnmounted(() => {
    mounted = false
    emit('waiting', false)
})

async function decide(approve: boolean, forSession = false) {
    if (!approval.value || busy.value) return
    busy.value = true
    error.value = ''
    try {
        await request(path + '/' + encodeURIComponent(approval.value.callId), { approve, forSession })
        if (mounted) {
            approval.value = undefined
            emit('waiting', false)
        }
    } catch (failure) {
        if (mounted) error.value = failure instanceof Error ? failure.message : '审批提交失败'
    } finally { busy.value = false }
}

async function revoke(server: string) {
    if (busy.value) return
    busy.value = true
    error.value = ''
    try {
        await request('/conversations/' + encodeURIComponent(props.conversation) + '/mcp-session/'
            + encodeURIComponent(server) + '/revoke', {})
        if (mounted) {
            sessions.value = sessions.value.filter(session => session.server !== server)
            notice.value = '已撤销此服务的会话许可'
        }
    } catch (failure) {
        if (mounted) error.value = failure instanceof Error ? failure.message : '无法撤销会话许可'
    } finally { busy.value = false }
}

async function resolve(callId: string, outcome: Outcome) {
    if (busy.value) return
    busy.value = true
    error.value = ''
    notice.value = ''
    try {
        await request(path + '/' + encodeURIComponent(callId) + '/resolution', { outcome })
        if (mounted) {
            unresolved.value = unresolved.value.filter(item => item.callId !== callId)
            notice.value = outcome === 'EXECUTED' ? '已记录远端操作已执行' : '已记录远端操作未执行'
        }
    } catch (failure) {
        if (mounted) error.value = failure instanceof Error ? failure.message : '核对结果提交失败'
    } finally { busy.value = false }
}

function formatArguments(value: string) {
    return JSON.stringify(JSON.parse(value), null, 2)
}
</script>

<template>
    <section v-if="approval || unresolved.length || sessions.length || error || notice" class="external-approval"
        :class="{ 'sessions-only': !approval && !unresolved.length && !error && !notice }" aria-label="外部操作">
        <p v-if="error" role="alert">{{ error }}</p>
        <p v-if="notice" role="status">{{ notice }}</p>
        <template v-if="approval">
            <h3>批准外部操作</h3>
            <p>{{ approval.action.server }} / {{ approval.action.tool }}</p>
            <dl v-if="approval.action.review">
                <dt>审阅的 Head SHA</dt><dd>{{ approval.action.review.head }}</dd>
                <dt>基线 SHA</dt><dd>{{ approval.action.review.baseline }}</dd>
                <dt>通过的远端检查</dt><dd>{{ approval.action.review.checks.join('、') }}</dd>
            </dl>
            <details open>
                <summary>操作参数</summary>
                <pre>{{ formatArguments(approval.action.arguments) }}</pre>
            </details>
            <p v-if="sessionAllowed" id="mcp-session-warning" class="session-warning">
                允许该服务用于当前对话的本次工作台会话。已固定的获准工具可直接写入外部服务，会话最长 30 分钟。
            </p>
            <div class="form-actions approval-actions">
                <button type="button" :disabled="busy" @click="decide(false)">拒绝操作</button>
                <button v-if="sessionAllowed" type="button" :disabled="busy" aria-describedby="mcp-session-warning"
                    @click="decide(true, true)">本会话允许此 MCP</button>
                <button type="button" class="primary" :disabled="busy" @click="decide(true)">批准这一次操作</button>
            </div>
        </template>
        <details v-if="sessions.length" class="session-access">
            <summary>本会话已允许 {{ sessions.length }} 个 MCP 服务</summary>
            <div v-for="session in sessions" :key="session.server" class="session-entry">
                <span>{{ session.server }} · {{ session.toolCount }} 个工具</span>
                <button type="button" :disabled="busy" @click="revoke(session.server)">撤销许可</button>
            </div>
        </details>
        <template v-if="unresolved.length">
            <h3>核对外部操作结果</h3>
            <p>请先独立核对远端。无法确认时保留待核对状态。</p>
            <article v-for="item in unresolved" :key="item.callId" class="unresolved-action">
                <p>{{ item.action.server }} / {{ item.action.tool }}</p>
                <details>
                    <summary>原操作参数</summary>
                    <pre>{{ formatArguments(item.action.arguments) }}</pre>
                </details>
                <div class="form-actions">
                    <button type="button" :disabled="busy" @click="resolve(item.callId, 'EXECUTED')">确认已执行</button>
                    <button type="button" :disabled="busy" @click="resolve(item.callId, 'NOT_EXECUTED')">确认未执行</button>
                </div>
            </article>
        </template>
    </section>
</template>

<style scoped>
.external-approval {
    padding: .75rem 1rem;
    margin-bottom: .65rem;
    border: 1px solid var(--line);
    border-radius: .75rem;
    overflow-wrap: anywhere;
}
.external-approval h3, .external-approval p, .external-approval dl { margin: 0 0 .5rem; }
.external-approval dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: .15rem .65rem; }
.external-approval dd { margin: 0; font-family: monospace; }
.external-approval pre { max-height: 7rem; overflow: auto; margin: .25rem 0 .5rem; white-space: pre-wrap; }
.approval-actions { flex-wrap: wrap; }
.approval-actions button, .session-entry button { min-height: 44px; }
.session-warning { padding: 8px; border-radius: 6px; background: var(--warn-bg); color: var(--warn); }
.session-access summary { width: fit-content; cursor: pointer; }
.session-entry { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; }
.unresolved-action { border-top: 1px solid var(--line); padding-top: .5rem; margin-top: .5rem; }
.external-approval.sessions-only { padding: 0; border: 0; margin-bottom: .3rem; }
.session-access { font-size: 13px; }
.session-access summary { padding: 6px 3px; color: var(--muted); }
.session-access summary:hover, .session-access[open] summary { color: var(--accent); }
.session-entry { border-top: 1px solid var(--line); padding: 4px; }
</style>
