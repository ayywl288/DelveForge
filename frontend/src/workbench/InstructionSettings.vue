<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { request } from './api'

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
    <form class="editor-form user-instructions" @submit.prevent="save">
        <label>用户 AGENTS.md
            <textarea v-model="text" rows="9" :disabled="busy" @input="saved = false" />
        </label>
        <small>用户指令适用于所有项目，工作副本的 AGENTS.md 可补充项目指令。两者修改后从下个新任务生效。排队、执行和暂停中的任务沿用原指令，临时调整可在对话中补充。</small>
        <p v-if="error" role="alert">{{ error }}</p>
        <div class="form-actions">
            <span v-if="saved" role="status">用户指令已保存</span>
            <button type="submit" class="primary" :disabled="busy || !readable">保存用户指令</button>
        </div>
    </form>
</template>
