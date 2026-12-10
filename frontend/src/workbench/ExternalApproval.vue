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

const props = defineProps<{ conversation: string; run: string }>()
const emit = defineEmits<{ waiting: [value: boolean] }>()
const approval = ref<Approval>()
const busy = ref(false), error = ref('')
const path = '/conversations/' + encodeURIComponent(props.conversation) + '/external-approval'
let mounted = true

onMounted(async () => {
    try {
        const { approval: current } = await request<{ approval: Approval | null }>(path)
        if (mounted && current?.runId === props.run) {
            approval.value = current
            emit('waiting', true)
        }
    } catch {
        if (mounted) error.value = '无法加载外部操作审批'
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

function formatArguments(value: string) {
    return JSON.stringify(JSON.parse(value), null, 2)
}
</script>

<template>
    <section v-if="approval || error" class="external-approval" aria-label="外部操作审批">
        <p v-if="error" role="alert">{{ error }}</p>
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
</style>
