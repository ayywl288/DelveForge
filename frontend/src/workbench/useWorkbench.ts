import { computed, onMounted, onUnmounted, reactive, ref } from 'vue'
import { reconcile, subscribe, type Snapshot, type Update } from './conversationStream'
import { isTransportError, request, type Ack, type Conversation, type Feed, type Foreground, type Project, type RuntimeSettings } from './api'
import { useSubmission } from './submission'

const selectionKey = 'delveforge.workbench.selection'
const mcpReturnKey = selectionKey + '.mcpReturn'
const key = (kind: string, id: string) => 'delveforge.workbench.' + kind + '.' + id
const blankFeed = (foregrounds: Foreground[] = []): Feed => ({ messages: [], runs: [], foregrounds })

export function useWorkbench() {
    const projects = ref<Project[]>([])
    const conversations = ref<Conversation[]>([])
    const projectId = ref(''), conversationId = ref('')
    const project = computed(() => projects.value.find(p => p.id === projectId.value))
    const conversation = computed(() => conversations.value.find(c => c.id === conversationId.value))
    const settings = ref<RuntimeSettings>()
    const feed = ref<Feed>(blankFeed()), foregrounds = computed<Foreground[]>(() => feed.value.foregrounds ?? [])
    const run = computed(() => feed.value.runs[0])
    const active = computed(() => ['RUNNING', 'RECONCILING', 'BLOCKED', 'STOPPING'].includes(run.value?.state ?? ''))
    const elsewhere = computed(() => foregrounds.value.find(owner => owner.projectId === projectId.value
        && owner.conversationId !== conversationId.value))
    const loading = ref(true), pending = ref(false), problem = ref(''), notice = ref('')
    let feedback: { conversation: string; requestId: string; state: 'sending' | 'transport' | 'rejected' | 'saved' } | undefined
    // 设置页、导航等也能报告错误。由它们接管的提示不再属于之前的投递。
    const error = computed({ get: () => problem.value, set: (message: string) => {
        feedback = undefined
        problem.value = message
    } })
    const submission = useSubmission(conversationId, accepted)
    const { draft, selectedSkillIds, limit, deliveries, observeAccepted } = submission
    const exhausted = computed(() => run.value?.state === 'PAUSED' && run.value.detail === '已达到本任务的模型请求总上限')
    const minLimit = computed(() => run.value?.state === 'PAUSED'
        ? Math.max(run.value.allowance, run.value.requests + (exhausted.value ? 1 : 0)) : 1)
    const validLimit = computed(() => limit.value === '' ? !exhausted.value
        : Number.isInteger(limit.value) && limit.value >= minLimit.value && limit.value <= 10000)
    const reconnecting = ref(false), catalogRevision = ref(0), environmentRevision = ref(0)
    let navigation = 0, projectsRevision = 0, disposed = false
    let unsubscribe: (() => void) | undefined
    function tell(e: unknown) { error.value = e instanceof Error ? e.message : String(e) }
    function remember() { localStorage.setItem(selectionKey, JSON.stringify([projectId.value, conversationId.value])) }

    // 授权期间其他标签页可能改变全局选择。这里只保存当前标签页的两个 ID，草稿仍由 submission 管理。
    function rememberMcpSelection() {
        sessionStorage.setItem(mcpReturnKey, JSON.stringify([projectId.value, conversationId.value]))
    }

    function closeStream() {
        unsubscribe?.()
        unsubscribe = undefined
        reconnecting.value = false
    }

    function navigationState(frame: Snapshot | Update) {
        if (frame.projects) {
            projectsRevision++
            projects.value = frame.projects
        }
        if (frame.conversations) conversations.value = frame.conversations
    }

    function openStream(id: string) {
        let apply: ReturnType<typeof reconcile>
        unsubscribe = subscribe(id, snapshot => {
            const { projects: _projects, conversations: _conversations, ...view } = snapshot
            navigationState(snapshot)
            feed.value = view
            apply = reconcile(feed.value)
            for (const message of snapshot.messages) observeAccepted(id, message)
            loading.value = false
            reconnecting.value = false
            catalogRevision.value++
            environmentRevision.value++
        }, update => {
            apply(update)
            for (const message of update.messages ?? []) observeAccepted(id, message)
            navigationState(update)
            if (update.catalogChanged) catalogRevision.value++
            if (update.environmentChanged) environmentRevision.value++
        }, () => { reconnecting.value = true })
    }
    async function selectConversation(id: string) {
        navigation++
        closeStream()
        conversationId.value = id
        feed.value = blankFeed(id ? foregrounds.value : [])
        notice.value = ''; error.value = ''; loading.value = !!id
        if (id) sessionStorage.setItem(key('last', projectId.value), id)
        remember()
        if (id) openStream(id)
    }
    async function selectProject(id: string, preferred = '') {
        closeStream()
        const turn = ++navigation
        projectId.value = id; conversationId.value = ''; conversations.value = []
        feed.value = blankFeed(id ? foregrounds.value : []); loading.value = !!id
        notice.value = ''; error.value = ''; limit.value = ''
        if (!id) { remember(); return }
        try {
            const list = await request<Conversation[]>('/projects/' + id + '/conversations')
            if (turn !== navigation || disposed) return
            conversations.value = list
            const last = preferred || sessionStorage.getItem(key('last', id))
            await selectConversation(list.find(c => c.id === last)?.id || list[0]?.id || '')
        } catch (e) { if (turn === navigation && !disposed) { loading.value = false; tell(e) } }
    }
    async function load() {
        let selected: string[] = []
        try {
            const returning = new URLSearchParams(window.location.search).get('settings') === 'mcp'
            const saved = returning ? sessionStorage.getItem(mcpReturnKey) : null
            sessionStorage.removeItem(mcpReturnKey)
            selected = JSON.parse(saved ?? localStorage.getItem(selectionKey) ?? '[]') || []
        } catch { /* 使用默认项目。 */ }
        const turn = navigation
        try {
            const list = await request<Project[]>('/projects')
            if (disposed || turn !== navigation) return
            projects.value = list
            const ready = projects.value.filter(p => p.state === 'READY')
            await selectProject(ready.find(p => p.id === selected[0])?.id || ready[0]?.id || '', selected[1])
        } catch (e) { if (!disposed && turn === navigation) { loading.value = false; tell(e) } }
    }
    onMounted(async () => {
        await Promise.all([load(), request<RuntimeSettings>('/settings').then(s => { settings.value = s }).catch(tell)])
    })
    onUnmounted(() => { disposed = true; closeStream() })

    async function action(f: () => Promise<void>, scope = conversationId.value): Promise<boolean> {
        if (pending.value) return false
        pending.value = true; error.value = ''; notice.value = ''
        try { await f(); return true }
        catch (e) { if (scope === conversationId.value) tell(e); return false }
        finally { pending.value = false }
    }
    async function createProject(name: string, source: string, workspace: string, onFailure: (failure: unknown) => void) {
        let created = false
        await action(async () => {
            let p: { id: string }
            try {
                p = await request('/projects', { name: name.trim(), source: source.trim() || null,
                    workspace: workspace.trim() || undefined })
            } catch (failure) {
                onFailure(failure)
                return
            }
            // 副本已创建，后续加载失败不能把表单留作导入重试。
            created = true
            const revision = projectsRevision
            const list = await request<Project[]>('/projects')
            if (!disposed && revision === projectsRevision) projects.value = list
            let conversation = ''
            try {
                const created = await request<{id: string}>('/projects/' + p.id + '/conversations', { title: '项目对话' })
                conversation = created.id
            } catch (e) {
                await selectProject(p.id)
                tell(e)
                return
            }
            await selectProject(p.id, conversation)
        })
        return created
    }
    function createConversation(title: string) {
        const project = projectId.value
        return action(async () => {
            const c = await request<{id: string}>('/projects/' + project + '/conversations', { title: title.trim() })
            await selectProject(project, c.id)
        })
    }
    const sending = new Set<string>()
    const retrying = reactive(new Set<string>())
    function displayed(id: string, key: string) {
        if (!disposed && conversationId.value === id && feedback?.conversation === id && feedback.requestId === key) {
            return feedback
        }
    }
    function accepted(id: string, key: string, ack?: Ack) {
        const current = displayed(id, key)
        if (!current || current.state === 'rejected' || current.state === 'saved' && !ack) return
        current.state = 'saved'
        problem.value = ''
        notice.value = ack && !ack.runId ? '等待此对话继续' : ''
    }
    async function sendDelivery(id: string, frozen: ReturnType<typeof submission.freeze>, retry = false) {
        const key = frozen.body.requestId, attempts = retry ? retrying : sending
        if (attempts.has(key)) return false
        attempts.add(key)
        feedback = { conversation: id, requestId: key, state: 'sending' }
        problem.value = ''; notice.value = ''
        try {
            await submission.post(id, frozen)
            return true
        } catch (failure) {
            const current = displayed(id, key)
            const transport = isTransportError(failure)
            if (current?.state === 'saved' && transport) return true
            if (current && !(transport && current.state === 'rejected')) {
                current.state = transport ? 'transport' : 'rejected'
                problem.value = failure instanceof Error ? failure.message : String(failure)
                notice.value = ''
            }
            return false
        } finally {
            attempts.delete(key)
        }
    }
    async function send() {
        const id = conversationId.value, owner = submission.owner.value
        if (owner && (sending.has(owner) || retrying.has(owner))) return false
        if (pending.value || !id || !draft.value.trim() || loading.value
            || (!active.value && run.value?.state !== 'PAUSED' && !validLimit.value)) return false
        const requestLimit = !active.value && run.value?.state !== 'PAUSED' && typeof limit.value === 'number' ? limit.value : undefined
        return sendDelivery(id, submission.freeze(requestLimit))
    }
    async function retry(requestId: string) {
        const id = conversationId.value, frozen = submission.delivery(requestId)
        if (pending.value || !id || !frozen) return false
        return sendDelivery(id, frozen, true)
    }
    function control(op: 'continue' | 'stop' | 'reconcile' | 'cancel-queue') {
        const id = conversationId.value, current = run.value
        if (!id || (op !== 'continue' && !current) || (op === 'continue' && exhausted.value && !validLimit.value)) return
        return action(async () => {
            const path = op === 'continue' ? '/conversations/' + id + '/continue' : '/runs/' + current!.id + '/' + op
            await request(path, op === 'continue' && exhausted.value && typeof limit.value === 'number' ? { requestLimit: limit.value } : {})
            if (id === conversationId.value) limit.value = ''
        })
    }
    return { rememberMcpSelection, projects, conversations, projectId, conversationId, project, conversation, feed, run, settings,
        active, elsewhere, loading, pending, error, notice, draft, selectedSkillIds, deliveries, retrying, retry, limit, exhausted, minLimit, validLimit,
        reconnecting, catalogRevision, environmentRevision,
        selectProject, selectConversation, createProject, createConversation, send, control, action }
}
