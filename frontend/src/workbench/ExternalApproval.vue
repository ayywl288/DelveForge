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

type Outcome = 'EXECUTED' | 'NOT_EXECUTED'

const props = defineProps<{ conversation: string; run?: string }>()
const emit = defineEmits<{ waiting: [value: boolean] }>()
const approval = ref<Approval>()
const unresolved = ref<Approval[]>([])
const busy = ref(false), error = ref('')
const notice = ref('')
const path = '/conversations/' + encodeURIComponent(props.conversation) + '/external-approval'
let mounted = true

onMounted(async () => {
    try {
        const { approval: current, unresolved: unknown = [] } = await request<{
            approval: Approval | null; unresolved: Approval[]
        }>(path)
        if (!mounted) return
        unresolved.value = unknown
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

async function decide(approve: boolean) {
    if (!approval.value || busy.value) return
    busy.value = true
    error.value = ''
    try {
        await request(path + '/' + encodeURIComponent(approval.value.callId), { approve })
        if (mounted) {
            approval.value = undefined
            emit('waiting', false)
        }
    } catch (failure) {
        if (mounted) error.value = failure instanceof Error ? failure.message : '审批提交失败'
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
    <section v-if="approval || unresolved.length || error || notice" class="external-approval" aria-label="外部操作">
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
            <div class="form-actions">
                <button type="button" :disabled="busy" @click="decide(false)">拒绝操作</button>
                <button type="button" class="primary" :disabled="busy" @click="decide(true)">批准这一次操作</button>
            </div>
        </template>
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
    border: 1px solid var(--border, GrayText);
    border-radius: .75rem;
    overflow-wrap: anywhere;
}
.external-approval h3, .external-approval p, .external-approval dl { margin: 0 0 .5rem; }
.external-approval dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: .15rem .65rem; }
.external-approval dd { margin: 0; font-family: monospace; }
.external-approval pre { max-height: 7rem; overflow: auto; margin: .25rem 0 .5rem; white-space: pre-wrap; }
.unresolved-action { border-top: 1px solid var(--border, GrayText); padding-top: .5rem; margin-top: .5rem; }
</style>
