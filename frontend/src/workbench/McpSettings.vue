<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { request } from './api'

type Authentication = 'NONE' | 'HOST_CREDENTIALS' | 'OAUTH'
type Registration = 'DYNAMIC' | 'PRE_REGISTERED'
type State = 'DISABLED' | 'NOT_AUTHORIZED' | 'AUTHORIZING' | 'READY' | 'REAUTHORIZATION_REQUIRED'
    | 'INSUFFICIENT_PERMISSIONS' | 'NETWORK_FAILURE' | 'INVALID_CONFIGURATION'

interface Connection {
    id: string
    enabled: boolean
    url: string
    allowLoopbackHttp: boolean
    authentication: Authentication
    bearerTokenEnv: string | null
    credentialHeaders: Record<string, string>
    oauth: {
        registration: Registration
        issuer: string | null
        clientId: string | null
        scopes: string[]
        redirectHost: string
    } | null
}

interface Server {
    id: string
    state: State
    enabled: boolean
    toolCount: number
    discoveredTools: string[]
    tools: { id: string; detail: string }[]
    reason: string | null
    connection: Connection | null
    revision: string
    preset: boolean
}

interface Status {
    configError: string | null
    configRevision: string | null
    callbackPort: number
    servers: Server[]
}

const stateLabel: Record<State, string> = {
    DISABLED: '已禁用',
    NOT_AUTHORIZED: '未授权',
    AUTHORIZING: '授权中',
    READY: '已就绪',
    REAUTHORIZATION_REQUIRED: '需要重新授权',
    INSUFFICIENT_PERMISSIONS: '权限不足',
    NETWORK_FAILURE: '连接失败',
    INVALID_CONFIGURATION: '配置无效',
}

const props = defineProps<{ showOnReturn?: boolean }>()
const section = ref<HTMLElement>()
const status = ref<Status>()
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const edit = ref<Connection>()
const create = ref(false)
const editRevision = ref<string | null>(null)
const scopes = ref('')
const credentialHeaders = ref('')
const callback = ref('')
let refreshTimer: number | undefined

function oauthDefaults(): NonNullable<Connection['oauth']> {
    return { registration: 'DYNAMIC', issuer: null, clientId: null, scopes: [], redirectHost: '127.0.0.1' }
}

async function load() {
    if (loading.value) return
    loading.value = true
    error.value = ''
    try {
        status.value = await request<Status>('/mcp')
    } catch {
        error.value = '无法读取 MCP 连接状态'
    } finally {
        loading.value = false
    }
}

function setup(connection?: Connection) {
    editRevision.value = status.value?.configRevision ?? null
    create.value = !connection
    edit.value = connection
        ? { ...connection, oauth: connection.oauth ? { ...connection.oauth } : oauthDefaults() }
        : {
            id: '', enabled: true, url: '', allowLoopbackHttp: false, authentication: 'OAUTH',
            bearerTokenEnv: null, credentialHeaders: {}, oauth: oauthDefaults(),
        }
    scopes.value = connection?.oauth?.scopes.join(' ') ?? ''
    credentialHeaders.value = Object.entries(connection?.credentialHeaders ?? {}).map(
        ([name, reference]) => name + '=' + reference,
    ).join('\n')
    error.value = ''
}

const redirect = computed(() => {
    const connection = edit.value
    const oauth = connection?.oauth
    if (connection?.authentication !== 'OAUTH' || !oauth?.issuer?.trim()
            || !/^[a-z0-9][a-z0-9_-]{0,39}$/.test(connection.id.trim()) || !status.value?.callbackPort) {
        return null
    }
    return { issuer: oauth.issuer.trim(), id: connection.id.trim(), host: oauth.redirectHost, port: status.value.callbackPort }
})
watch(redirect, async (value, _previous, onCleanup) => {
    callback.value = ''
    if (!value || !window.crypto?.subtle) return
    let current = true
    onCleanup(() => { current = false })
    const bytes = await window.crypto.subtle.digest('SHA-256', new TextEncoder().encode(value.issuer))
    const tag = Array.from(new Uint8Array(bytes).slice(0, 16), byte => byte.toString(16).padStart(2, '0')).join('')
    if (current) {
        callback.value = 'http://' + value.host + ':' + value.port + '/api/workbench/mcp/oauth/callback/' + value.id + '/' + tag
    }
})

function validatedHeaders() {
    const headers = Object.create(null) as Record<string, string>
    for (const line of credentialHeaders.value.split('\n').map(value => value.trim()).filter(Boolean)) {
        const pair = /^([A-Za-z][A-Za-z0-9-]*)\s*=\s*(DELVEFORGE_[A-Z0-9_]+)$/.exec(line)
        if (!pair || Object.hasOwn(headers, pair[1]!.toLowerCase())) {
            throw new Error('每行填写一个不同的凭据请求头，格式为 请求头名=宿主变量名')
        }
        headers[pair[1]!.toLowerCase()] = pair[2]!
    }
    return headers
}

async function save(connection: Connection, revision: string | null, isNew: boolean) {
    await request('/mcp/connections', { connection, configRevision: revision, create: isNew })
}

async function update(work: () => Promise<void>) {
    saving.value = true
    error.value = ''
    try {
        await work()
        await load()
    } catch (failure) {
        error.value = failure instanceof Error ? failure.message : '无法更新 MCP 连接'
    } finally {
        saving.value = false
    }
}

function submit() {
    const draft = edit.value
    if (!draft) return
    void update(async () => {
        const oauth = draft.authentication === 'OAUTH' ? draft.oauth : null
        const connection = {
            ...draft, id: draft.id.trim(), url: draft.url.trim(),
            bearerTokenEnv: draft.authentication === 'HOST_CREDENTIALS' ? draft.bearerTokenEnv?.trim() || null : null,
            credentialHeaders: draft.authentication === 'HOST_CREDENTIALS' ? validatedHeaders() : {},
            oauth: oauth && {
                ...oauth, issuer: oauth.issuer?.trim() || null,
                clientId: oauth.registration === 'PRE_REGISTERED' ? oauth.clientId?.trim() || null : null,
                scopes: scopes.value.trim().split(/\s+/).filter(Boolean),
            },
        }
        await save(connection, editRevision.value, create.value)
        edit.value = undefined
    })
}

function connectionUrl(server: Server, action: string) {
    return '/mcp/connections/' + encodeURIComponent(server.id) + '/' + action
}

function setEnabled(connection: Connection, enabled: boolean) {
    void update(() => save({ ...connection, enabled }, status.value?.configRevision ?? null, false))
}

function disconnect(server: Server) {
    void update(() => request(connectionUrl(server, 'disconnect'), { revision: server.revision }))
}

function authorizationOpened() {
    window.clearTimeout(refreshTimer)
    refreshTimer = window.setTimeout(() => { void load() }, 900)
}

function focused() {
    void load()
}

onMounted(async () => {
    window.addEventListener('focus', focused)
    await load()
    if (props.showOnReturn) {
        await nextTick()
        section.value?.scrollIntoView({ block: 'start' })
    }
})
onUnmounted(() => {
    window.removeEventListener('focus', focused)
    window.clearTimeout(refreshTimer)
})
</script>

<template>
    <section ref="section" class="mcp-settings" aria-label="MCP 连接">
        <div class="mcp-heading">
            <h3>MCP 连接</h3>
            <div class="mcp-actions">
                <button type="button" :disabled="loading || saving" @click="load">刷新状态</button>
                <button type="button" :disabled="!status?.configRevision || saving || !!edit" @click="setup()">添加连接</button>
            </div>
        </div>
        <p v-if="error || status?.configError" role="alert">{{ error || status?.configError }}</p>
        <p v-if="loading && !status" role="status">正在读取连接…</p>
        <form v-if="edit" class="editor-form mcp-editor" aria-label="连接配置" @submit.prevent="submit">
            <label>连接 ID
                <input v-model.trim="edit.id" :disabled="!create" required maxlength="40" pattern="[a-z0-9][a-z0-9_\-]{0,39}">
            </label>
            <label>MCP 端点
                <input v-model.trim="edit.url" type="url" required placeholder="https://mcp.example.com/mcp">
            </label>
            <label>认证方式
                <select v-model="edit.authentication">
                    <option value="OAUTH">OAuth</option>
                    <option value="HOST_CREDENTIALS">宿主令牌或 API Key</option>
                    <option value="NONE">无认证</option>
                </select>
            </label>

            <template v-if="edit.authentication === 'OAUTH' && edit.oauth">
                <label>客户端注册
                    <select v-model="edit.oauth.registration">
                        <option value="DYNAMIC">动态注册（DCR）</option>
                        <option value="PRE_REGISTERED">预注册公有客户端</option>
                    </select>
                </label>
                <label>授权服务器 issuer
                    <input v-model.trim="edit.oauth.issuer" type="url" :required="edit.oauth.registration === 'PRE_REGISTERED'">
                </label>
                <label v-if="edit.oauth.registration === 'PRE_REGISTERED'">Client ID
                    <input v-model.trim="edit.oauth.clientId" required maxlength="512" autocomplete="off">
                </label>
                <label>OAuth scope
                    <input v-model.trim="scopes" placeholder="用空格分隔，留空时从服务器发现">
                </label>
                <label>回调主机
                    <select v-model="edit.oauth.redirectHost">
                        <option>127.0.0.1</option>
                        <option>localhost</option>
                    </select>
                </label>
                <label v-if="callback">回调 URI
                    <input :value="callback" readonly>
                </label>
            </template>

            <template v-else-if="edit.authentication === 'HOST_CREDENTIALS'">
                <label>Bearer 令牌的宿主变量
                    <input v-model.trim="edit.bearerTokenEnv" placeholder="DELVEFORGE_MCP_TOKEN" autocomplete="off">
                </label>
                <label>凭据请求头
                    <textarea v-model="credentialHeaders" rows="2" placeholder="X-API-Key=DELVEFORGE_MCP_API_KEY" />
                </label>
            </template>

            <div class="mcp-actions">
                <label><input v-model="edit.enabled" type="checkbox"> 启用连接</label>
                <label v-if="edit.url.startsWith('http:')">
                    <input v-model="edit.allowLoopbackHttp" type="checkbox"> 允许本机 HTTP
                </label>
            </div>
            <div class="mcp-actions">
                <button type="submit" :disabled="saving">保存连接</button>
                <button type="button" :disabled="saving" @click="edit = undefined">取消</button>
            </div>
        </form>

        <ul v-if="status?.servers.length" class="mcp-list">
            <li v-for="server in status.servers" :key="server.id">
                <div class="mcp-row">
                    <div>
                        <strong>{{ server.id }}</strong>
                        <small>{{ stateLabel[server.state] }}<template v-if="server.state === 'READY'"> ·
                            {{ server.toolCount }} 个可用工具</template></small>
                    </div>
                    <div v-if="server.connection && !server.preset" class="mcp-actions">
                        <button type="button" :disabled="saving || !!edit" @click="setup(server.connection)">编辑</button>
                        <template v-if="server.connection.authentication === 'OAUTH'">
                            <form v-if="server.enabled" :action="'/api/workbench' + connectionUrl(server, 'authorize')"
                                method="post" target="_blank" rel="noopener" @submit="authorizationOpened">
                                <input type="hidden" name="revision" :value="server.revision">
                                <button type="submit" :disabled="saving">
                                    {{ server.state === 'NOT_AUTHORIZED' ? '连接并授权' : '重新授权' }}
                                </button>
                            </form>
                            <button type="button" :disabled="saving" @click="disconnect(server)">断开</button>
                            <button v-if="!server.enabled" type="button" :disabled="saving"
                                @click="setEnabled(server.connection, true)">启用</button>
                        </template>
                        <button v-else type="button" :disabled="saving"
                            @click="setEnabled(server.connection, !server.enabled)">{{ server.enabled ? '断开' : '连接' }}</button>
                    </div>
                </div>
                <small v-if="server.reason">{{ server.reason }}</small>
                <details v-if="server.discoveredTools.length">
                    <summary>已发现工具（{{ server.discoveredTools.length }}）</summary>
                    <ul class="discovered-tools">
                        <li v-for="tool in server.discoveredTools" :key="tool">{{ tool }}</li>
                    </ul>
                </details>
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
.mcp-heading, .mcp-row, .mcp-actions { display: flex; align-items: center; flex-wrap: wrap; gap: .5rem; }
.mcp-heading, .mcp-row { justify-content: space-between; }
.mcp-heading h3 { margin: 0; }
.mcp-editor { margin-top: .75rem; padding: .75rem 0; border-top: 1px solid var(--border, GrayText); }
.mcp-list { list-style: none; padding: 0; margin: .5rem 0 0; }
.mcp-list > li { padding: .75rem 0; border-bottom: 1px solid var(--border, GrayText); overflow-wrap: anywhere; }
.mcp-settings small { display: block; }
.mcp-settings details { margin-top: .375rem; }
.discovered-tools { padding-inline-start: 1.2rem; }
</style>
