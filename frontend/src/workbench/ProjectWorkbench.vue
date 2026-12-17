<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import BrandSymbol from '../components/BrandSymbol.vue'
import Icon from '../components/NavigationIcon.vue'
import AppearanceSwitcher from './AppearanceSwitcher.vue'
import ConversationComposer from './ConversationComposer.vue'
import ExternalApproval from './ExternalApproval.vue'
import ProjectForm from './ProjectForm.vue'
import ModelPicker from './ModelPicker.vue'
import InstructionSettings from './InstructionSettings.vue'
import SkillSettings from './SkillSettings.vue'
import McpSettings from './McpSettings.vue'
import { rememberModel } from './modelPreferences'
import ProviderSettings from './ProviderSettings.vue'
import Transcript from './Transcript.vue'
import WorkbenchDetails from './WorkbenchDetails.vue'
import WorkbenchDialog from './WorkbenchDialog.vue'
import WorkbenchNavigation from './WorkbenchNavigation.vue'
import { previewPresentation, recordedChanges, timeline } from './activity'
import { endMcpApprovalSession, request, stateText, type ModelCatalog, type ModelChoice } from './api'
import { useWorkbench } from './useWorkbench'
import { publicRead } from './publicRead'
import './workbench-settings.css'

const { rememberMcpSelection, projects, conversations, projectId, conversationId, project, conversation, feed, run, settings, active, elsewhere,
    loading, pending, error, notice, draft, selectedSkillIds, deliveries, retrying, retry, limit, exhausted, minLimit, validLimit, reconnecting,
    catalogRevision, environmentRevision, selectProject, selectConversation,
    createProject, createConversation, send, control, action } = useWorkbench()
const catalog = ref<ModelCatalog>({ providers: [], models: [] })
const conversationSettings = computed(() => settings.value && ({ ...settings.value, ...feed.value.modelInfo }))
const settingsProvider = ref('deepseek')
const locked = computed(() => !!run.value && !['COMPLETED', 'STOPPED', 'FAILED'].includes(run.value.state))
const catalogRead = publicRead(() => request<ModelCatalog>('/models'), value => { catalog.value = value })
const refreshCatalog = catalogRead.refresh
watch(catalogRevision, () => loadCatalog())
onUnmounted(catalogRead.close)
function loadCatalog() { void refreshCatalog().catch(e => { error.value = e.message }) }
function providerSettings(provider: string) {
    settingsProvider.value = provider
    openSettings('model')
}
async function chooseModel(choice: ModelChoice) {
    const id = conversationId.value, previous = feed.value.model
    await action(async () => {
        await request('/conversations/' + id + '/model', choice)
        if (previous) rememberModel(previous)
        rememberModel(choice)
    })
}
const previews = computed(() => previewPresentation(feed.value.messages, feed.value.activePreviewRouteIds))
const entries = computed(() => timeline(feed.value, previews.value))
const progress = computed(() => {
    const current = run.value
    if (!current || reconnecting.value || loading.value) return ''
    if (current.state === 'RECONCILING') return '正在核对上次执行'
    if (current.state !== 'RUNNING') return ''
    const tool = feed.value.activeTools?.find(row => row.run_id === current.id)
    if (tool) return (tool.frames.length ? '正在执行 ' : '已准入 ') + tool.name
    if (current.waitingForModel) return '等待模型回复'
    return '任务进行中'
})
const changes = computed(() => recordedChanges(entries.value))
const links = computed(() => previews.value.links)
const queued = computed(() => run.value?.state === 'QUEUED')
const approvalPending = ref(false)
const approvalRevision = ref(0)
const starting = computed(() => !!conversation.value && !loading.value && !entries.value.length && !run.value)
const media = window.matchMedia('(max-width: 860px)')
const narrow = ref(media.matches), expanded = ref(true), mobileNav = ref(false)
const setWidth = () => { narrow.value = media.matches; mobileNav.value = false }
onMounted(() => media.addEventListener('change', setWidth))
onUnmounted(() => media.removeEventListener('change', setWidth))
const inspector = ref(false)
const inspectButton = ref<HTMLButtonElement>()
const dockMedia = window.matchMedia('(min-width: 1160px)')
const docked = ref(dockMedia.matches)
function resizeInspector() {
    docked.value = dockMedia.matches
    inspector.value = false
}
onMounted(() => dockMedia.addEventListener('change', resizeInspector))
onUnmounted(() => dockMedia.removeEventListener('change', resizeInspector))
function closeInspector() {
    inspector.value = false
    nextTick(() => inspectButton.value?.focus())
}
watch(projectId, () => { inspector.value = false })
function openFolder() {
    action(() => request<void>('/projects/' + projectId.value + '/open', {}))
}
const categories = {
    preferences: '用户偏好', model: '模型与用量', skills: 'Skills', mcp: 'MCP 服务', workspace: '工作副本',
} as const
type Category = keyof typeof categories
const parameters = new URLSearchParams(window.location.search)
const requestedCategory = parameters.get('settings') ?? (parameters.get('panel') === 'mcp' ? 'mcp' : '')
const initialCategory = Object.hasOwn(categories, requestedCategory) ? requestedCategory as Category : null
const settingsCategory = ref<Category | null>(initialCategory)
const rail = ref<HTMLElement>()
const panel = ref<'' | 'project' | 'conversation'>('')
const projectError = ref('')
let formRevision = 0
onMounted(() => {
    if (initialCategory === 'model') loadCatalog()
    window.addEventListener('pagehide', endMcpApprovalSession)
})
onUnmounted(() => window.removeEventListener('pagehide', endMcpApprovalSession))

function openSettings(category: Category = 'preferences') {
    settingsCategory.value = category
    const url = new URL(window.location.href)
    url.searchParams.delete('panel')
    url.searchParams.set('settings', category)
    window.history.replaceState(window.history.state, '', url)
    if (category === 'model') loadCatalog()
}

function closeSettings() {
    settingsCategory.value = null
    const url = new URL(window.location.href)
    url.searchParams.delete('settings')
    url.searchParams.delete('panel')
    window.history.replaceState(window.history.state, '', url)
    void nextTick(() => (rail.value?.querySelector<HTMLButtonElement>('.nav-bottom') ?? navToggle.value)?.focus())
}
const formName = ref(''), importing = ref(false)
const navToggle = ref<HTMLButtonElement>(), scroll = ref<HTMLElement>()
const composer = ref<InstanceType<typeof ConversationComposer>>()
const following = ref(true)
function trackScroll() {
    if (scroll.value) following.value = scroll.value.scrollHeight - scroll.value.scrollTop - scroll.value.clientHeight < 56
}
function latest() { if (scroll.value) scroll.value.scrollTop = scroll.value.scrollHeight; following.value = true }
// 文本重排、软键盘和窗口尺寸变化也会改变底部位置。
watch(scroll, (element, _previous, cleanup) => {
    if (!element || typeof ResizeObserver === 'undefined') return
    const observer = new ResizeObserver(() => { if (following.value) latest() })
    observer.observe(element)
    if (element.firstElementChild) observer.observe(element.firstElementChild)
    cleanup(() => observer.disconnect())
}, { flush: 'post' })
watch(conversationId, () => { following.value = true })
watch(entries, () => { if (following.value) latest() }, { flush: 'post' })

function closeNavigation() {
    mobileNav.value = false
    nextTick(() => navToggle.value?.focus())
}
function navigate(id: string, isProject: boolean) {
    mobileNav.value = false
    if (isProject) {
        if (projectId.value !== id) void selectProject(id)
    } else if (conversationId.value !== id) void selectConversation(id)
    if (narrow.value) nextTick(() => navToggle.value?.focus())
}
function form(mode: 'project' | 'conversation', fromFolder = false) {
    formRevision++; projectError.value = ''
    formName.value = ''; error.value = ''; importing.value = fromFolder
    mobileNav.value = false; panel.value = mode
}
function closeForm() {
    formRevision++; projectError.value = ''; panel.value = ''
}
async function finishForm(result: Promise<boolean>) {
    const revision = formRevision
    if (await result && revision === formRevision) { closeForm(); await nextTick(); composer.value?.focus() }
}
function submitProject(name: string, path: string, workspace: string) {
    const revision = formRevision
    projectError.value = ''
    void finishForm(createProject(name, path, workspace, failure => {
        if (revision === formRevision && panel.value === 'project') {
            projectError.value = failure instanceof Error ? failure.message : String(failure)
        }
    }))
}
function seed(text: string) { draft.value = text; composer.value?.focus() }
function backToRun() {
    if (elsewhere.value) void selectProject(elsewhere.value.projectId, elsewhere.value.conversationId)
}
const navProps = computed(() => ({ projects: projects.value, conversations: conversations.value, projectId: projectId.value,
    conversationId: conversationId.value, foregrounds: feed.value.foregrounds ?? [] }))
const navEvents = { project: (id: string) => navigate(id, true), conversation: (id: string) => navigate(id, false),
    settings: () => { mobileNav.value = false; openSettings() },
    newProject: () => form('project'), newConversation: () => form('conversation'),
    collapse: () => { expanded.value = false; nextTick(() => navToggle.value?.focus()) } }
</script>
<template>
    <div class="workbench" :class="{ 'with-rail': expanded && !narrow, inspecting: inspector && docked && project }">
        <aside v-if="expanded && !narrow" ref="rail" class="rail"><WorkbenchNavigation v-bind="navProps" v-on="navEvents" /></aside>
        <main class="desk">
            <header class="topbar"><div class="breadcrumbs">
                <button v-if="narrow || !expanded" ref="navToggle" class="icon-btn nav-toggle" aria-label="展开项目与对话" title="展开项目与对话"
                    :aria-expanded="narrow ? mobileNav : expanded"
                    @click="narrow ? mobileNav = true : expanded = true"><Icon name="sidebar" /></button>
                <Icon class="crumb-icon" name="folder" /><span class="project-crumb" :title="project?.name">{{ project?.name || '项目工作台' }}</span>
                <template v-if="conversation"><span class="separator">/</span><h1 :title="conversation.title">{{ conversation.title }}</h1></template>
            </div>
            <div class="top-actions">
                <span v-if="run" class="state-chip" :data-state="run.state" role="status"><i aria-hidden="true" />{{ stateText[run.state] || run.state }}</span>
                <AppearanceSwitcher />
                <button v-if="project" ref="inspectButton" type="button" class="workspace-btn"
                    aria-label="工作区" title="工作副本、文件写入和本机预览" :aria-expanded="inspector"
                    @click="inspector = !inspector">
                    <Icon name="inspector" /><span>工作区</span>
                    <span v-if="changes.length" class="count" :title="changes.length + ' 次文件写入'">{{ changes.length }}</span>
                </button>
            </div></header>
            <div v-if="error && !panel && !settingsCategory" class="error-banner" role="alert">{{ error }}<button class="icon-btn" aria-label="关闭提示" @click="error = ''"><Icon name="close" /></button></div>
            <p v-if="reconnecting" class="muted" role="status">正在重新连接对话…</p>
            <section v-if="!conversation" class="welcome-page">
                <div v-if="loading" role="status" class="muted">正在载入工作台…</div>
                <div v-else class="welcome">
                    <span class="welcome-mark"><BrandSymbol /></span>
                    <h2>{{ project ? project.name : '从一个项目开始' }}</h2>
                    <p>{{ project ? (project.detail || '在这个项目中开始第一段开发对话。') : '导入本机代码，或创建一个空项目。对话和工作副本保存在你的电脑上。' }}</p>
                    <div v-if="!project" class="welcome-actions"><button class="primary" @click="form('project', true)"><Icon name="folder" />导入本机项目</button><button @click="form('project')"><Icon name="plus" />创建空项目</button></div>
                    <button v-else-if="project.state === 'READY'" class="primary" @click="form('conversation')"><Icon name="plus" />新建对话</button>
                </div>
            </section>
            <template v-else>
                <div class="conversation-body" :class="{ starting }">
                    <section v-if="!starting" ref="scroll" class="conversation-scroll" aria-label="对话记录" tabindex="0" @scroll.passive="trackScroll">
                        <div class="reading-column"><p v-if="loading" role="status" class="muted">正在载入对话…</p>
                            <Transcript :key="conversationId" :project-id="projectId" :conversation="conversationId"
                                :entries="entries" :runs="feed.runs" />
                        </div>
                    </section>
                    <div class="compose-region">
                        <div v-if="starting" class="greeting"><span class="welcome-mark"><BrandSymbol /></span>
                            <h2>想在这个项目里做什么？</h2></div>
                        <button v-if="!following && !starting" class="jump" @click="latest"><Icon name="down" />回到最新</button>
                        <ExternalApproval v-if="conversationId" :key="`${conversationId}:${run?.id}:${run?.state}:${run?.detail}:${approvalRevision}`"
                            :conversation="conversationId" :run="run?.state === 'PAUSED' ? run.id : undefined"
                            @waiting="approvalPending = $event" />
                        <div v-if="progress" class="reply-wait">
                            <span role="status">{{ progress }}<span class="reply-dots" aria-hidden="true"><i /><i /><i /></span></span>
                        </div>
                        <ConversationComposer ref="composer" v-model="draft" v-model:limit="limit" v-model:selected="selectedSkillIds"
                            :deliveries="deliveries" :retrying="retrying" :conversation="conversationId" @retry="retry" :run="run" :active="active"
                            :pending="pending" :loading="loading" :exhausted="exhausted" :min-limit="minLimit" :valid-limit="validLimit"
                            :queued="queued" :away="!!elsewhere" :default-limit="settings?.defaultRequestLimit" :notice="notice" :submission-error="error"
                            :approval-pending="approvalPending"
                            @send="send" @control="control" @return-to-run="backToRun">
                            <template #models>
                                <ModelPicker v-if="feed.model" :key="conversationId" :choice="feed.model" :catalog="catalog"
                                    :locked="locked" :busy="pending || loading" @choose="chooseModel"
                                    @settings="providerSettings" @refresh="loadCatalog" />
                            </template>
                        </ConversationComposer>
                        <div v-if="starting && !draft" class="starters"><button @click="seed('请介绍这个项目的目录结构和启动方式。')"><Icon name="folder" />了解项目结构</button>
                            <button @click="seed('请检查工作副本中的近期改动，并告诉我需要验证哪些行为。')"><Icon name="git" />检查近期改动</button></div>
                    </div>
                </div>
            </template>
        </main>
        <component v-if="project && inspector" :is="docked ? 'aside' : WorkbenchDialog"
            class="inspector" aria-label="工作区" title="工作区" @close="closeInspector" @keydown.esc="closeInspector">
            <header v-if="docked"><h2>工作区</h2>
                <button class="icon-btn" aria-label="关闭工作区" @click="closeInspector"><Icon name="close" /></button>
            </header>
            <div class="inspection-content" tabindex="0" :key="conversationId">
                <WorkbenchDetails mode="workspace" compact :project="project" :changes="changes"
                    :previews="links" :pending="pending" @open="openFolder" />
            </div>
        </component>
        <WorkbenchDialog v-if="narrow && mobileNav" title="项目与对话" drawer class="navigation-dialog" @close="closeNavigation">
            <WorkbenchNavigation v-bind="navProps" mobile v-on="navEvents" />
        </WorkbenchDialog>
        <WorkbenchDialog v-if="settingsCategory" title="设置" class="settings-dialog" @close="closeSettings">
            <div class="settings-layout">
                <nav class="settings-categories" aria-label="设置分类">
                    <button v-for="(label, category) in categories" :key="category" type="button"
                        :aria-current="settingsCategory === category ? 'page' : undefined"
                        @click="openSettings(category)">{{ label }}</button>
                </nav>
                <div :key="settingsCategory" class="settings-content" role="region"
                    :aria-label="categories[settingsCategory]" tabindex="0">
                    <h3 v-if="settingsCategory !== 'mcp'" id="settings-category-title">{{ categories[settingsCategory] }}</h3>
                    <p v-if="error" class="error-banner" role="alert">{{ error }}</p>
                    <InstructionSettings v-if="settingsCategory === 'preferences'" />
                    <SkillSettings v-else-if="settingsCategory === 'skills'" :key="projectId" :project="project" />
                    <McpSettings v-else-if="settingsCategory === 'mcp'" :show-on-return="initialCategory === 'mcp'"
                        @authorizing="rememberMcpSelection" @updated="approvalRevision++" />
                    <ProviderSettings v-else-if="settingsCategory === 'model'" :catalog="catalog"
                        :initial="settingsProvider" :choice="feed.model" :refresh="refreshCatalog" />
                    <p v-else-if="!project" class="muted">选择项目后可查看工作副本。</p>
                    <p v-else class="settings-project">{{ project.name }}</p>
                    <WorkbenchDetails v-if="settingsCategory === 'model' || settingsCategory === 'workspace'"
                        :mode="settingsCategory" :project="project" :environment-revision="environmentRevision"
                        :changes="changes" :previews="links" :settings="conversationSettings" :run="run"
                        :pending="pending" @open="openFolder" />
                </div>
            </div>
        </WorkbenchDialog>
        <WorkbenchDialog v-if="panel" :key="panel" :title="panel === 'project' ? '新建或导入项目' : '新建对话'"
            @close="closeForm">
            <p v-if="panel === 'conversation' && error" class="error-banner" role="alert">{{ error }}</p>
            <ProjectForm v-if="panel === 'project'" :from-folder="importing" :pending="pending"
                :submit-error="projectError" @cancel="closeForm" @submit="submitProject" />
            <form v-else-if="panel === 'conversation'" class="editor-form" @submit.prevent="formName.trim() && finishForm(createConversation(formName))">
                <label>对话名称<input v-model="formName" required maxlength="160" autofocus></label>
                <div class="form-actions"><button type="button" @click="closeForm">取消</button>
                    <button class="primary" :disabled="pending || !formName.trim()">{{ pending ? '正在创建…' : '创建对话' }}</button></div>
            </form>
        </WorkbenchDialog>
    </div>
</template>
