<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import Icon from '../components/NavigationIcon.vue'
import { request } from './api'

const props = defineProps<{ fromFolder: boolean; pending: boolean; submitError?: string }>()
const emit = defineEmits<{ submit: [name: string, source: string, workspace: string]; cancel: [] }>()
const importing = ref(props.fromFolder)
const name = ref(''), source = ref(''), workspace = ref('')
const picking = ref<'source' | 'workspace' | null>(null), error = ref('')
const manual = ref(false), chooseButton = ref<HTMLButtonElement>()
const expectedPath = ref(''), pathError = ref('')
let picker: AbortController | undefined
const valid = computed(() => name.value.trim() && (!importing.value || source.value.trim()))

watch([name, source, workspace, importing], (_, __, onCleanup) => {
    expectedPath.value = ''; pathError.value = ''
    if (!valid.value) return
    const controller = new AbortController()
    const timer = window.setTimeout(async () => {
        const query = new URLSearchParams({ name: name.value.trim(),
            source: importing.value ? source.value.trim() : '', workspace: workspace.value.trim() })
        try {
            const result = await request<{path: string}>('/projects/workspace/preview?' + query, undefined, controller.signal)
            if (!controller.signal.aborted) expectedPath.value = result.path ?? ''
        } catch (failure) {
            if (!controller.signal.aborted && failure instanceof Error) pathError.value = failure.message
        }
    }, 180)
    onCleanup(() => { window.clearTimeout(timer); controller.abort() })
})

function useManualPath() {
    cancelPicker()
    manual.value = true
}

function cancelPicker() {
    picker?.abort()
    picker = undefined
    picking.value = null
}
onBeforeUnmount(cancelPicker)

function folderName(path: string) {
    return path.split(/[\\/]/).filter(Boolean).at(-1)?.slice(0, 160) ?? ''
}

async function chooseFolder(destination = false) {
    if (picking.value || props.pending) return
    const current = new AbortController()
    picker = current
    picking.value = destination ? 'workspace' : 'source'
    error.value = ''
    try {
        const path = '/projects/choose-folder' + (destination ? '?destination=true' : '')
        const selection = await request<{ path: string | null }>(path, {}, current.signal)
        if (current.signal.aborted) return
        if (selection.path && destination) {
            workspace.value = selection.path
        } else if (selection.path) {
            if (!name.value.trim() || name.value === folderName(source.value)) name.value = folderName(selection.path)
            source.value = selection.path
            manual.value = false
        }
    } catch {
        if (current.signal.aborted) return
        error.value = '无法打开本机选择器。可以重试，或手动输入文件夹路径。'
        if (!destination) manual.value = true
    } finally {
        if (picker === current) {
            picker = undefined
            picking.value = null
            await nextTick()
            if (!destination && document.activeElement === document.body) chooseButton.value?.focus({ preventScroll: true })
        }
    }
}

function submit() {
    if (valid.value && !picking.value && !props.pending) emit('submit', name.value, importing.value ? source.value : '', workspace.value)
}
</script>
<template>
    <form class="editor-form" @submit.prevent="submit">
        <fieldset class="project-mode" :disabled="!!picking || pending">
            <legend class="sr-only">项目来源</legend>
            <label><input v-model="importing" type="radio" :value="false">空项目</label>
            <label><input v-model="importing" type="radio" :value="true">从本机导入</label>
        </fieldset>
        <div v-if="importing" class="source-field">
            <span id="source-label">项目文件夹</span>
            <div class="folder-selection" role="group" aria-labelledby="source-label">
                <code v-if="source && !manual" class="selected-source" :title="source">{{ source }}</code>
                <button ref="chooseButton" type="button" :disabled="!!picking || pending" @click="chooseFolder()">
                    <Icon name="folder" />{{ picking === 'source' ? '正在选择…' : source ? '更换文件夹' : '选择文件夹…' }}
                </button>
            </div>
            <button v-if="!manual" class="manual-source" type="button" :disabled="pending"
                @click="useManualPath">手动输入路径</button>
            <label v-else class="manual-path"><span class="sr-only">本机源目录</span>
                <input v-model="source" aria-label="本机源目录" placeholder="文件夹的完整路径" :disabled="!!picking || pending">
            </label>
        </div>
        <label>项目名称<input v-model="name" required maxlength="160" :autofocus="!fromFolder"></label>
        <div class="source-field">
            <label class="manual-path">工作副本位置
                <input v-model="workspace" :placeholder="importing ? '留空：使用源项目同级目录' : '留空：使用默认工作区'" :disabled="!!picking || pending">
            </label>
            <div class="folder-selection">
                <button type="button" :disabled="!!picking || pending" @click="chooseFolder(true)">
                    <Icon name="folder" />{{ picking === 'workspace' ? '正在选择…' : '选择工作区…' }}
                </button>
                <button v-if="workspace" type="button" :disabled="!!picking || pending" @click="workspace = ''">恢复默认</button>
            </div>
            <button v-if="picking" type="button" class="manual-source" @click="cancelPicker">取消选择</button>
            <small v-if="expectedPath" class="muted">
                预计创建在：<code class="selected-source">{{ expectedPath }}</code>
            </small>
            <small v-else-if="pathError && !submitError" class="muted">{{ pathError }}</small>
            <small v-else class="muted">自定义时填写父目录；同名自动编号，原目录保持不变。</small>
            <p v-if="error" role="alert">{{ error }}</p>
        </div>
        <p v-if="submitError" class="import-error" role="alert">{{ submitError }}</p>
        <div class="form-actions">
            <button type="button" @click="emit('cancel')">取消</button>
            <button class="primary" :disabled="pending || !!picking || !valid">{{ pending ? '正在创建…' : '创建工作副本' }}</button>
        </div>
    </form>
</template>

<style scoped>
.import-error {
    margin: 0;
    padding: 8px 12px;
    color: var(--bad);
    background: var(--bad-bg);
    border-radius: 8px;
    overflow-wrap: anywhere;
    font-size: 13px;
}
</style>
