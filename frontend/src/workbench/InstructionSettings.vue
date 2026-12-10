<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { request } from './api'

const text = ref(''), busy = ref(true), error = ref(''), saved = ref(false), readable = ref(false)
interface ServerStatus {
    id: string
    enabled: boolean
    configured: boolean
    ready: boolean
    toolCount: number
    reason: string | null
    tools: { id: string; detail: string }[]
}

const mcp = ref<{ configError: string | null; servers: ServerStatus[] }>()
const mcpBusy = ref(false), mcpError = ref('')

async function loadMcp() {
    mcpBusy.value = true
    mcpError.value = ''
    try { mcp.value = await request('/mcp') }
    catch { mcpError.value = '无法读取 MCP 连接状态' }
    finally { mcpBusy.value = false }
}

onMounted(async () => {
    void loadMcp()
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
    </form>
    <section class="mcp-settings" aria-label="MCP 连接">
        <div>
            <h3>MCP 连接</h3>
            <button type="button" :disabled="mcpBusy" @click="loadMcp">刷新状态</button>
        </div>
        <small>在工作台数据目录的 mcp.json 中配置连接。</small>
        <p v-if="mcpBusy" role="status">正在发现可用工具…</p>
        <p v-else-if="mcpError || mcp?.configError" role="alert">{{ mcpError || mcp?.configError }}</p>
        <ul v-if="!mcpBusy && !mcpError && mcp?.servers.length">
            <li v-for="server in mcp.servers" :key="server.id">
                <strong>{{ server.id }}</strong>
                <small>{{ server.enabled ? '已启用' : '已禁用' }} ·
                    {{ server.configured ? '凭据配置满足要求' : '缺少凭据或连接配置有误' }} ·
                    {{ server.ready ? '已就绪' : '未就绪' }} · {{ server.toolCount }} 个可用工具</small>
                <small v-if="server.reason">{{ server.reason }}</small>
                <details v-if="server.tools.length">
                    <summary>工具诊断</summary>
                    <small v-for="problem in server.tools" :key="problem.id">{{ problem.id }} · {{ problem.detail }}</small>
                </details>
            </li>
        </ul>
    </section>
</template>

<style scoped>
.mcp-settings { margin-top: 1.25rem; }
.mcp-settings > div { display: flex; justify-content: space-between; align-items: center; gap: .75rem; }
.mcp-settings h3 { margin: 0; }
.mcp-settings ul { list-style: none; padding: 0; margin: .4rem 0 0; }
.mcp-settings li { padding: .6rem 0; border-bottom: 1px solid var(--border, GrayText); overflow-wrap: anywhere; }
.mcp-settings small { display: block; }
</style>
