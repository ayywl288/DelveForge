<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { request } from './api'

const text = ref(''), busy = ref(true), error = ref(''), saved = ref(false), readable = ref(false)
const github = ref<{ enabled: boolean; configured: boolean; ready: boolean }>()
onMounted(async () => {
    void request<{ enabled: boolean; configured: boolean; ready: boolean }>('/github-issues')
        .then(status => { github.value = status }).catch(() => { /* 连接状态不影响编辑指令。 */ })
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
    <form class="editor-form" @submit.prevent="save">
        <label>用户 AGENTS.md<textarea v-model="text" rows="9" :disabled="busy" @input="saved = false" /></label>
        <small>适用于所有项目的新任务。项目工作副本根目录的 AGENTS.md 可补充这些指令。</small>
        <p v-if="error" role="alert">{{ error }}</p>
        <button type="submit" :disabled="busy || !readable">保存用户指令</button>
        <span v-if="saved" role="status">用户指令已保存</span>
        <p v-if="github">GitHub Issues · {{ !github.enabled ? '未启用' : !github.configured ? '缺少宿主凭据' : github.ready ? '已就绪' : '已配置，等待发现工具' }}</p>
    </form>
</template>
