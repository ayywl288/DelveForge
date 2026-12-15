<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import Icon from '../components/NavigationIcon.vue'
import type { Run } from './api'
import SkillPicker from './SkillPicker.vue'
const props = defineProps<{ conversation: string; retrying?: ReadonlySet<string>; deliveries: { requestId: string; text: string; selectedSkillIds: string[] }[]; run?: Run; active: boolean; pending: boolean; loading: boolean; exhausted: boolean;
    minLimit: number; validLimit: boolean; queued: boolean; away: boolean; defaultLimit?: number; notice: string;
    submissionError?: string; approvalPending?: boolean }>()
const selected = defineModel<string[]>('selected', { required: true })
const draft = defineModel<string>({ required: true })
const limit = defineModel<number | ''>('limit', { required: true })
const emit = defineEmits<{ send: []; retry: [id: string]; control: [op: 'stop' | 'continue' | 'reconcile' | 'cancel-queue']; returnToRun: [] }>()
const area = ref<HTMLTextAreaElement>()
const steering = computed(() => props.run?.state === 'RUNNING')
const canSend = computed(() => draft.value.trim() && !props.pending && !props.loading
    && (props.active || props.run?.state === 'PAUSED' || props.validLimit))
const showContinue = computed(() => props.run?.state === 'PAUSED')
// 只在用户激活当前控件时交接焦点。稍后的 HTTP 与 SSE 确认可能属于更早的草稿。
function focusEditorFrom(control?: EventTarget | null) {
    if (control && control === document.activeElement) area.value?.focus({ preventScroll: true })
}
const tools = ref<HTMLElement>()
let delayedClose: number | undefined
function cancelClose() { window.clearTimeout(delayedClose) }
function closeMenu(event?: Event) {
    const menu = tools.value?.querySelector<HTMLDetailsElement>('details[open]')
    if (!menu || (event?.target instanceof Node && menu.contains(event.target))) return
    cancelClose()
    menu.open = false
    if (!event) menu.querySelector('summary')?.focus()
}
function leaveMenu(event: PointerEvent) {
    if (event.pointerType !== 'mouse') return
    const menu = event.currentTarget as HTMLDetailsElement
    cancelClose()
    delayedClose = window.setTimeout(() => {
        if (!menu.matches(':hover') && !menu.querySelector(':focus-visible')) menu.open = false
    }, 180)
}
onMounted(() => document.addEventListener('pointerdown', closeMenu, true))
onUnmounted(() => {
    cancelClose()
    document.removeEventListener('pointerdown', closeMenu, true)
})
function submit(event?: SubmitEvent) {
    if (!canSend.value) return
    focusEditorFrom(event?.submitter)
    emit('send')
}
function retry(id: string, event: MouseEvent) {
    // 键盘或辅助技术激活按钮时，在它禁用或移除前移交焦点。
    if (event.detail === 0) focusEditorFrom(event.currentTarget)
    emit('retry', id)
}
function shortcut(e: KeyboardEvent) {
    if (e.key === 'Enter' && (e.ctrlKey || e.metaKey) && !e.isComposing) { e.preventDefault(); submit() }
}
function focus() { nextTick(() => area.value?.focus()) }
defineExpose({ focus })
</script>
<template>
    <div class="compose-stack">
        <div v-if="away" class="run-action"><Icon name="activity" /><span>本项目的另一段对话正在运行</span>
            <button type="button" @click="emit('returnToRun')">回到该对话</button></div>
        <div v-if="queued || showContinue || run?.state === 'BLOCKED' || run?.state === 'RECONCILING' || run?.state === 'STOPPING' || run?.state === 'FAILED'" class="run-action" :data-state="run?.state">
            <div class="run-reason"><strong>{{ exhausted ? '提高请求上限后可继续' : run?.state === 'BLOCKED' ? '前台执行待核对' : queued ? (away ? '等待本项目的前一项任务' : '等待空闲执行名额') : '任务状态' }}</strong>
                <span v-if="run?.detail">{{ run.detail }}</span></div>
            <label v-if="exhausted && !approvalPending" class="resume-limit">总上限<input v-model.number="limit" type="number" :min="minLimit" max="10000" :placeholder="String(run?.allowance)"></label>
            <button v-if="queued" type="button" :disabled="pending" @click="emit('control','cancel-queue')">取消排队</button>
            <button v-if="showContinue" type="button" :disabled="pending" @click="emit('control','stop')">结束此任务</button>
            <button v-if="showContinue && !approvalPending" type="button" :disabled="pending || (exhausted && !validLimit)" @click="emit('control','continue')">继续此对话</button>
            <button v-if="run?.state === 'BLOCKED'" type="button" :disabled="pending" @click="emit('control','reconcile')">重新核对执行</button>
        </div>
        <form class="composer" novalidate @submit.prevent="submit">
            <label for="task" class="sr-only">{{ active ? '补充或纠正当前任务' : '给 DelveForge 的消息' }}</label>
            <textarea id="task" ref="area" v-model="draft" rows="2" maxlength="64000" @keydown="shortcut"
                :placeholder="steering ? '补充要求，或纠正正在执行的任务…' : active ? '补充内容会先保存在此对话…' : '描述任务，或询问项目中的代码…'" />
            <div ref="tools" class="composer-tools" @keydown.esc="closeMenu()" @focusin="closeMenu">
                <details v-if="!active && !queued && run?.state !== 'PAUSED'" class="budget-menu"
                    name="composer-menu" @pointerenter="cancelClose" @pointerleave="leaveMenu">
                    <summary title="任务额度"><Icon name="sliders" /><span>任务额度</span></summary>
                    <label>任务请求总上限<input v-model.number="limit" type="number" min="1" max="10000" :placeholder="String(defaultLimit ?? '')"><small>1 至 10,000 次请求</small></label>
                </details>
                <SkillPicker :key="conversation" :submission-error="submissionError" :conversation="conversation" v-model="selected"
                    name="composer-menu" @pointerenter="cancelClose" @pointerleave="leaveMenu" />
                <span class="shortcut">Ctrl / ⌘ + Enter</span>
                <slot name="models" />
                <button v-if="active" class="steer-btn" type="submit" :disabled="!canSend" aria-label="发送补充">补充</button>
                <button v-if="active" class="stop-btn" type="button" title="停止任务" aria-label="停止任务"
                    :disabled="pending || run?.state === 'STOPPING'" @click="emit('control','stop')"><Icon name="stop" /></button>
                <button v-else class="send-btn" type="submit" :disabled="!canSend" aria-label="发送消息"
                    title="发送消息"><Icon name="send" /></button>
            </div>
        </form>
        <div v-for="item in deliveries" :key="item.requestId" class="ack delivery-recovery">
            <span>等待确认 · {{ item.text.slice(0, 40) }} {{ item.selectedSkillIds.join('、') }}</span>
            <button type="button" :disabled="pending || retrying?.has(item.requestId)" @click="retry(item.requestId, $event)">重试原消息</button>
        </div>
        <div v-if="notice" class="ack" role="status"><Icon name="check" />{{ notice }}</div>
    </div>
</template>
