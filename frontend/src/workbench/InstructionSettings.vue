<script setup lang="ts">
import { onMounted, ref } from 'vue'
import McpSettings from './McpSettings.vue'
import { request } from './api'

defineProps<{ focusMcp?: boolean }>()

const text = ref(''), busy = ref(true), error = ref(''), saved = ref(false), readable = ref(false)
onMounted(async () => {
    try {
        text.value = (await request<{ text: string }>('/instructions')).text
        readable.value = true
    } catch (failure) { error.value = failure instanceof Error ? failure.message : '无法读取用户指令' }
    finally { busy.value = false }
})
async function save() {
    busy.value = true
    saved.value = false
    error.value = ''
    try { await request('/instructions', { text: text.value }); saved.value = true }
    catch (failure) { error.value = failure instanceof Error ? failure.message : '保存失败' }
    finally { busy.value = false }
}
</script>
<template>
    <McpSettings :show-on-return="focusMcp" />
    <details class="instruction-settings">
        <summary>用户指令</summary>
        <form class="editor-form" @submit.prevent="save">
            <label>用户 AGENTS.md<textarea v-model="text" rows="9" :disabled="busy" @input="saved = false" /></label>
            <small>适用于所有项目的新任务。项目工作副本根目录的 AGENTS.md 可补充这些指令。</small>
            <p v-if="error" role="alert">{{ error }}</p>
            <button type="submit" :disabled="busy || !readable">保存用户指令</button>
            <span v-if="saved" role="status">用户指令已保存</span>
        </form>
    </details>
</template>

<style scoped>
:global(.wb-dialog.workbench-preferences) { width: min(560px, calc(100% - 24px)); }
.instruction-settings { padding-top: 8px; border-top: 1px solid var(--line); }
.instruction-settings > summary { width: fit-content; padding: 8px 2px; cursor: pointer; }
.instruction-settings form { margin: 9px 0 4px; }
</style>
