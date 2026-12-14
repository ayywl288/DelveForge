<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { request } from './api'

type Authentication = 'NONE' | 'HOST_CREDENTIALS' | 'OAUTH'
type Registration = 'AUTO' | 'DYNAMIC' | 'PRE_REGISTERED'
type State = 'DISABLED' | 'NOT_AUTHORIZED' | 'AUTHORIZING' | 'READY' | 'REAUTHORIZATION_REQUIRED'
    | 'INSUFFICIENT_PERMISSIONS' | 'NETWORK_FAILURE' | 'INVALID_CONFIGURATION' | 'NEEDS_CLIENT_ID'
    | 'AUTHORIZATION_FAILED' | 'DISCOVERY_TIMEOUT'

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

interface Diagnostic {
    id: string
    detail: string
}

type Inspection = 'directory' | 'diagnostics' | 'connection'

interface Server {
    id: string
    state: State
    enabled: boolean
    toolCount: number
    discoveredTools: string[]
    tools: Diagnostic[]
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
    NEEDS_CLIENT_ID: '待配置 Client ID',
    NOT_AUTHORIZED: '未授权',
    AUTHORIZING: '授权中',
    READY: '已就绪',
    REAUTHORIZATION_REQUIRED: '需要重新授权',
    INSUFFICIENT_PERMISSIONS: '权限不足',
    NETWORK_FAILURE: '连接失败',
    DISCOVERY_TIMEOUT: '目录读取超时',
    INVALID_CONFIGURATION: '配置无效',
    AUTHORIZATION_FAILED: '授权未完成',
}

const props = defineProps<{ showOnReturn?: boolean }>()
const emit = defineEmits<{ updated: []; authorizing: [] }>()
const heading = ref<HTMLHeadingElement>()
const editor = ref<HTMLFormElement>()
const clientId = ref<HTMLInputElement>()
const callbackField = ref<HTMLInputElement>()
const status = ref<Status>()
const servers = computed(() => status.value?.servers.filter(server => !server.preset || server.enabled) ?? [])
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const edit = ref<Connection>()
const quick = ref(false)
const quickUrl = ref('')
const quickInput = ref<HTMLInputElement>()
const addButton = ref<HTMLButtonElement>()
const create = ref(false)
const editRevision = ref<string | null>(null)
const scopes = ref('')
const credentialHeaders = ref('')
const callback = ref('')
const copyStatus = ref('')
const inspection = ref<{ id: string; panel: Inspection }>()
let opener: HTMLElement | undefined
const authorizationSaved = ref(false)

function isInspecting(id: string, panel: Inspection) {
    return inspection.value?.id === id && inspection.value.panel === panel
}

function toggleInspection(id: string, panel: Inspection) {
    inspection.value = isInspecting(id, panel) ? undefined : { id, panel }
}

function isConnectionLimit(server: Server, issue: Diagnostic) {
    return issue.id === 'mcp:' + server.id && issue.detail === '可用工具已达到单连接上限'
}

function reachedConnectionLimit(server: Server) {
    return server.tools.some(issue => isConnectionLimit(server, issue))
}

function toolIssues(server: Server) {
    return server.tools.filter(issue => !isConnectionLimit(server, issue))
}

function schemaRejectionCount(server: Server) {
    return server.tools.filter(issue => issue.id.startsWith('mcp:' + server.id + '/')
        && (issue.detail === '工具参数 schema 不兼容，请检查参数类型及约束'
            || issue.detail === '工具参数 schema 无法解析')).length
}

function closeMenu(event: MouseEvent) {
    if (event.currentTarget instanceof HTMLElement && event.target instanceof Element
            && event.target.closest('button')) {
        event.currentTarget.hidePopover()
    }
}

function oauthDefaults(): NonNullable<Connection['oauth']> {
    return { registration: 'AUTO', issuer: null, clientId: null, scopes: [], redirectHost: '127.0.0.1' }
}

let latestLoad = 0
async function load(replacePending = false) {
    if (loading.value && !replacePending) return
    const sequence = ++latestLoad
    loading.value = true
    error.value = ''
    try {
        const response = await request<Status>('/mcp')
        if (sequence === latestLoad) status.value = response
    } catch {
        if (sequence === latestLoad) error.value = '无法读取 MCP 连接状态'
    } finally {
        if (sequence === latestLoad) loading.value = false
    }
}

async function showQuick() {
    authorizationSaved.value = false
    quick.value = true
    await nextTick()
    quickInput.value?.focus()
}

async function closeQuick() {
    quick.value = false
    await nextTick()
    addButton.value?.focus()
}

async function setup(event: MouseEvent, connection?: Connection, focusClientId = false) {
    authorizationSaved.value = false
    const trigger = event.currentTarget instanceof HTMLElement ? event.currentTarget : undefined
    const menu = trigger?.closest('[popover]')
    opener = quick.value ? addButton.value
        : menu && connection ? document.getElementById('mcp-more-trigger-' + connection.id) ?? undefined : trigger
    quick.value = false
    editRevision.value = status.value?.configRevision ?? null
    create.value = !connection
    edit.value = connection
        ? { ...connection, oauth: connection.oauth ? { ...connection.oauth } : oauthDefaults() }
        : {
            id: '', enabled: true, url: quickUrl.value, allowLoopbackHttp: false, authentication: 'OAUTH',
            bearerTokenEnv: null, credentialHeaders: {}, oauth: oauthDefaults(),
        }
    scopes.value = connection?.oauth?.scopes.join(' ') ?? ''
    credentialHeaders.value = Object.entries(connection?.credentialHeaders ?? {}).map(
        ([name, reference]) => name + '=' + reference,
    ).join('\n')
    error.value = ''
    await nextTick()
    const input = focusClientId ? clientId.value : editor.value?.querySelector<HTMLInputElement>('input:not(:disabled)')
    input?.focus()
}

async function closeEditor() {
    edit.value = undefined
    await nextTick()
    if (opener?.isConnected && !opener.matches(':disabled')) {
        opener.focus()
    } else {
        heading.value?.focus()
    }
}

function cancelEditor() {
    error.value = ''
    void closeEditor()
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
    copyStatus.value = ''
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

async function copyCallback() {
    try {
        await navigator.clipboard.writeText(callback.value)
        copyStatus.value = '已复制回调 URI'
    } catch {
        callbackField.value?.focus()
        callbackField.value?.select()
        copyStatus.value = '已选中回调 URI，请使用系统复制快捷键'
    }
}

function connectionName(server: Server) {
    if (!server.connection || !/-[a-f0-9]{10}$/.test(server.id)) return server.id
    return new URL(server.connection.url).hostname
}

function authLabel(connection: Connection) {
    const { authentication, oauth } = connection
    if (authentication === 'OAUTH') {
        if (oauth?.registration === 'AUTO') return 'OAuth · 自动选择'
        return oauth?.registration === 'DYNAMIC' ? 'OAuth · 动态注册' : 'OAuth · 预注册'
    }
    return authentication === 'HOST_CREDENTIALS' ? '宿主凭据' : '无认证'
}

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

async function update(work: () => Promise<void>, afterSave?: () => void) {
    saving.value = true
    error.value = ''
    try {
        await work()
        afterSave?.()
        await load(true)
        emit('updated')
    } catch (failure) {
        error.value = failure instanceof Error ? failure.message : '无法更新 MCP 连接'
    } finally {
        saving.value = false
    }
}

async function submit() {
    const draft = edit.value
    if (!draft) return
    let saved = false
    await update(async () => {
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
        saved = true
    })
    if (saved) {
        await closeEditor()
    }
}

function connectionUrl(server: Server, action: string) {
    return '/mcp/connections/' + encodeURIComponent(server.id) + '/' + action
}

function setEnabled(connection: Connection, enabled: boolean) {
    void update(() => save({ ...connection, enabled }, status.value?.configRevision ?? null, false))
}

function removeConnection(server: Server) {
    const revision = status.value?.configRevision
    const endpoint = server.connection?.url ?? ''
    const target = endpoint ? server.id + '\n' + endpoint : server.id
    if (!revision || !window.confirm('删除以下连接及其本地授权？\n' + target)) return
    void update(() => request(connectionUrl(server, 'remove'), { revision }), () => {
        const current = status.value
        if (current) {
            status.value = { ...current, configRevision: null,
                servers: current.servers.filter(connection => connection.id !== server.id) }
        }
        if (inspection.value?.id === server.id) inspection.value = undefined
    })
}

function disconnect(server: Server) {
    void update(() => request(connectionUrl(server, 'disconnect'), { revision: server.revision }))
}

function focused() {
    void load()
}

onMounted(async () => {
    window.addEventListener('focus', focused)
    if (props.showOnReturn) {
        const url = new URL(window.location.href)
        if (url.searchParams.get('oauth') === 'saved') {
            authorizationSaved.value = true
            url.searchParams.delete('oauth')
            window.history.replaceState(window.history.state, '', url)
        }
        await nextTick()
        heading.value?.focus()
    }
    await load()
})
onUnmounted(() => {
    window.removeEventListener('focus', focused)
})
</script>

<template>
    <section class="mcp-settings" aria-labelledby="mcp-connection-heading">
        <div class="mcp-heading">
            <h3 id="mcp-connection-heading" ref="heading" tabindex="-1">MCP 服务</h3>
            <div v-show="!quick && !edit" class="mcp-actions">
                <button type="button" class="mcp-quiet" :disabled="loading || saving" @click="load()">刷新状态</button>
                <button ref="addButton" type="button" class="primary"
                    :disabled="!status?.configRevision || saving || !!edit || quick"
                    @click="showQuick">添加服务</button>
            </div>
        </div>
        <p v-if="authorizationSaved && !edit && !quick" class="mcp-note" role="status">授权已保存，连接状态和可用工具见下方列表。</p>
        <p v-if="!edit && (error || status?.configError)" class="mcp-error" role="alert">
            {{ error || status?.configError }}
        </p>
        <p v-if="loading && !status" class="mcp-note" role="status">正在读取连接…</p>

        <form v-if="quick" class="mcp-editor mcp-quick" aria-label="添加 MCP 服务"
            action="/api/workbench/mcp/connections/connect" method="post"
            @submit="emit('authorizing')">
            <input type="hidden" name="configRevision" :value="status?.configRevision">
            <label for="mcp-quick-url">MCP 服务 URL</label>
            <input id="mcp-quick-url" ref="quickInput" v-model.trim="quickUrl" name="url" type="url" required
                placeholder="https://mcp.example.com/mcp">
            <details class="mcp-tools">
                <summary>高级设置</summary>
                <label class="mcp-local">
                    <input name="allowLoopbackHttp" value="true" type="checkbox"> 允许本机 HTTP 调试
                </label>
                <button type="button" @click="setup($event)">手动配置连接</button>
            </details>
            <div class="mcp-actions mcp-submit">
                <button type="button" @click="closeQuick">取消</button>
                <button type="submit" class="primary">连接</button>
            </div>
        </form>

        <form v-if="edit" ref="editor" class="mcp-editor" aria-labelledby="mcp-editor-heading" @submit.prevent="submit">
            <h4 id="mcp-editor-heading">{{ create ? '添加连接' : '编辑 ' + edit.id }}</h4>
            <fieldset class="mcp-fields">
                <legend>连接信息</legend>
                <label>连接 ID
                    <input v-model.trim="edit.id" :disabled="!create" required maxlength="40"
                        pattern="[a-z0-9][a-z0-9_\-]{0,39}">
                </label>
                <label>认证方式
                    <select v-model="edit.authentication">
                        <option value="OAUTH">OAuth</option>
                        <option value="HOST_CREDENTIALS">宿主令牌或 API Key</option>
                        <option value="NONE">无认证</option>
                    </select>
                </label>
                <label class="mcp-wide">MCP 端点
                    <input v-model.trim="edit.url" type="url" required placeholder="https://mcp.example.com/mcp">
                </label>
            </fieldset>

            <fieldset v-if="edit.authentication === 'OAUTH' && edit.oauth" class="mcp-fields">
                <legend>OAuth 客户端</legend>
                <label>客户端注册
                    <select v-model="edit.oauth.registration">
                        <option value="AUTO">自动选择</option>
                        <option value="DYNAMIC">动态注册（DCR）</option>
                        <option value="PRE_REGISTERED">预注册公有客户端</option>
                    </select>
                </label>
                <label>OAuth scope
                    <input v-model.trim="scopes" placeholder="空格分隔，留空时自动发现" aria-describedby="mcp-scope-hint">
                </label>
                <small id="mcp-scope-hint" class="sr-only">多个 scope 用空格分隔。</small>
                <label class="mcp-wide">授权服务器 issuer
                    <input v-model.trim="edit.oauth.issuer" type="url" :required="edit.oauth.registration === 'PRE_REGISTERED'">
                </label>
                <label>回调主机
                    <select v-model="edit.oauth.redirectHost">
                        <option>127.0.0.1</option>
                        <option>localhost</option>
                    </select>
                </label>
                <div v-if="edit.oauth.registration === 'PRE_REGISTERED'" class="mcp-wide mcp-registration">
                    <label v-if="callback" for="mcp-callback">回调 URI</label>
                    <span v-else>回调 URI</span>
                    <small id="mcp-callback-hint">在服务商的公有应用中登记此地址。</small>
                    <div v-if="callback" class="mcp-copy">
                        <input id="mcp-callback" ref="callbackField" :value="callback" readonly
                            aria-describedby="mcp-callback-hint" spellcheck="false">
                        <button type="button" @click="copyCallback">复制回调 URI</button>
                    </div>
                    <small v-else>填入连接 ID 和授权服务器 issuer 后显示。</small>
                    <span class="mcp-copy-status" role="status">{{ copyStatus }}</span>
                    <label class="mcp-client-id" for="mcp-client-id">Client ID</label>
                    <input id="mcp-client-id" ref="clientId" v-model.trim="edit.oauth.clientId"
                        maxlength="512" autocomplete="off" spellcheck="false" aria-describedby="mcp-client-id-hint">
                    <small id="mcp-client-id-hint">填写已登记公有应用的 Application ID。留空可先保存，补齐后才能授权。</small>
                </div>
            </fieldset>

            <fieldset v-else-if="edit.authentication === 'HOST_CREDENTIALS'" class="mcp-fields">
                <legend>宿主凭据</legend>
                <label class="mcp-wide">Bearer 令牌的宿主变量
                    <input v-model.trim="edit.bearerTokenEnv" placeholder="DELVEFORGE_MCP_TOKEN" autocomplete="off">
                </label>
                <label class="mcp-wide">凭据请求头
                    <textarea v-model="credentialHeaders" rows="2" placeholder="X-API-Key=DELVEFORGE_MCP_API_KEY" />
                </label>
            </fieldset>

            <div class="mcp-actions mcp-flags">
                <label><input v-model="edit.enabled" type="checkbox"> 启用连接</label>
                <label v-if="edit.url.startsWith('http:')">
                    <input v-model="edit.allowLoopbackHttp" type="checkbox"> 允许本机 HTTP
                </label>
            </div>
            <p v-if="error || status?.configError" class="mcp-error" role="alert">{{ error || status?.configError }}</p>
            <div class="mcp-actions mcp-submit">
                <button type="button" :disabled="saving" @click="cancelEditor">取消</button>
                <button type="submit" class="primary" :disabled="saving">{{ saving ? '正在保存…' : '保存连接' }}</button>
            </div>
        </form>

        <ul v-if="servers.length" class="mcp-list">
            <li v-for="server in servers" :key="server.id" class="mcp-connection" :data-connection="server.id">
                <div class="mcp-row">
                    <div class="mcp-identity">
                        <h4>{{ connectionName(server) }}</h4>
                        <span class="mcp-state" :data-state="server.state">{{ stateLabel[server.state] }}</span>
                    </div>
                    <div class="mcp-actions">
                        <button v-if="server.discoveredTools.length" type="button" class="mcp-counts"
                            :aria-label="'工具目录 ' + connectionName(server) + '，发现 '
                                + server.discoveredTools.length + '，可用 ' + server.toolCount"
                            :aria-expanded="isInspecting(server.id, 'directory')"
                            :aria-controls="isInspecting(server.id, 'directory') ? 'mcp-directory-' + server.id : undefined"
                            @click="toggleInspection(server.id, 'directory')">
                            <span>发现 {{ server.discoveredTools.length }}</span>
                            <span>可用 {{ server.toolCount }}</span>
                        </button>
                        <span v-else class="mcp-counts"><span>发现 0</span><span>可用 {{ server.toolCount }}</span></span>
                        <template v-if="server.connection && !server.preset">
                            <button v-if="server.state === 'NEEDS_CLIENT_ID'" type="button" class="primary"
                                :disabled="saving || !!edit" @click="setup($event, server.connection, true)">配置 Client ID</button>
                            <template v-else-if="server.connection.authentication === 'OAUTH'">
                                <form v-if="server.enabled && server.state !== 'AUTHORIZING' && server.state !== 'READY'"
                                    :action="'/api/workbench' + connectionUrl(server, 'authorize')"
                                    method="post" @submit="emit('authorizing')">
                                    <input type="hidden" name="revision" :value="server.revision">
                                    <button type="submit" :disabled="saving || !!edit"
                                        :class="{ primary: server.state === 'NOT_AUTHORIZED'
                                            || server.state === 'REAUTHORIZATION_REQUIRED'
                                            || server.state === 'AUTHORIZATION_FAILED' }">
                                        {{ server.state === 'NOT_AUTHORIZED' ? '连接并授权' : '重新授权' }}
                                    </button>
                                </form>
                                <button v-if="!server.enabled" type="button" :disabled="saving || !!edit"
                                    @click="setEnabled(server.connection, true)">启用</button>
                                <button v-else-if="server.state === 'AUTHORIZING'" type="button" class="mcp-quiet"
                                    :disabled="saving || !!edit" @click="disconnect(server)">取消授权</button>
                            </template>
                            <button v-else-if="!server.enabled" type="button" :disabled="saving || !!edit"
                                @click="setEnabled(server.connection, true)">连接</button>
                        </template>
                        <template v-if="!server.preset || server.connection || server.tools.length">
                            <button :id="'mcp-more-trigger-' + server.id" type="button" class="mcp-quiet"
                                :popovertarget="'mcp-more-menu-' + server.id"
                                :aria-label="'更多操作 ' + connectionName(server)">更多</button>
                            <div :id="'mcp-more-menu-' + server.id" class="mcp-menu" popover="auto"
                                role="group" :aria-label="'连接操作 ' + connectionName(server)" @click="closeMenu">
                                <button v-if="server.tools.length" type="button"
                                    @click="toggleInspection(server.id, 'diagnostics')">兼容诊断</button>
                                <button v-if="server.connection" type="button"
                                    @click="toggleInspection(server.id, 'connection')">连接详情</button>
                                <template v-if="server.connection && !server.preset">
                                    <button type="button" :disabled="saving || !!edit"
                                        @click="setup($event, server.connection)">编辑连接</button>
                                    <template v-if="server.connection.authentication === 'OAUTH'">
                                        <form v-if="server.state === 'READY'"
                                            :action="'/api/workbench' + connectionUrl(server, 'authorize')"
                                            method="post" @submit="emit('authorizing')">
                                            <input type="hidden" name="revision" :value="server.revision">
                                            <button type="submit" :disabled="saving || !!edit">重新授权</button>
                                        </form>
                                        <button v-if="server.enabled && server.state !== 'NOT_AUTHORIZED'
                                                && server.state !== 'AUTHORIZING'" type="button"
                                            :disabled="saving || !!edit" @click="disconnect(server)">断开授权</button>
                                        <button v-if="server.enabled" type="button" :disabled="saving || !!edit"
                                            @click="setEnabled(server.connection, false)">禁用连接</button>
                                    </template>
                                    <button v-else-if="server.enabled" type="button" :disabled="saving || !!edit"
                                        @click="setEnabled(server.connection, false)">断开</button>
                                </template>
                                <button v-if="!server.preset" type="button" :disabled="!status?.configRevision || saving || !!edit"
                                    @click="removeConnection(server)">删除连接</button>
                            </div>
                        </template>
                    </div>
                </div>
                <p v-if="server.reason && server.state !== 'DISABLED'
                        && (server.state !== 'NOT_AUTHORIZED' || server.connection?.authentication !== 'OAUTH')"
                    class="mcp-reason">{{ server.reason }}</p>
                <div v-if="isInspecting(server.id, 'directory')" :id="'mcp-directory-' + server.id"
                    class="mcp-directory" role="region" :aria-label="'工具目录 ' + connectionName(server)" tabindex="0">
                    <ul class="mcp-tool-list">
                        <li v-for="tool in server.discoveredTools" :key="tool"><code>{{ tool }}</code></li>
                    </ul>
                </div>
                <section v-else-if="isInspecting(server.id, 'diagnostics')" class="mcp-report"
                    :aria-labelledby="'mcp-diagnostics-title-' + server.id">
                    <h5 :id="'mcp-diagnostics-title-' + server.id">兼容诊断</h5>
                    <p v-if="reachedConnectionLimit(server)" class="mcp-note">
                        已达到单连接上限。后续候选未逐项检查。
                    </p>
                    <p class="mcp-note">已知 schema 拒绝 {{ schemaRejectionCount(server) }} 项</p>
                    <ul v-if="toolIssues(server).length" class="mcp-issues">
                        <li v-for="issue in toolIssues(server)" :key="issue.id + issue.detail">
                            <code>{{ issue.id.replace('mcp:' + server.id + '/', '') }}</code>
                            <small>{{ issue.detail }}</small>
                        </li>
                    </ul>
                </section>
                <section v-else-if="server.connection && isInspecting(server.id, 'connection')" class="mcp-report"
                    :aria-labelledby="'mcp-connection-title-' + server.id">
                    <h5 :id="'mcp-connection-title-' + server.id">连接详情</h5>
                    <small>{{ authLabel(server.connection) }}</small>
                    <small>{{ server.connection.url }}</small>
                </section>
            </li>
        </ul>
        <p v-else-if="status && !status.configError" class="mcp-note">还没有 MCP 连接。</p>
    </section>
</template>

<style scoped src="./mcp-settings.css"></style>
