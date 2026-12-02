import { computed, shallowRef, watch, type Ref } from 'vue'
import { HttpError, request, type Ack, type Message } from './api'

interface Draft { id: string; revision: number; text: string; skills: string[]; limit: number | ''; owner?: string }
interface Submission { requestId: string; text: string; selectedSkillIds: string[]; requestLimit?: number }
interface Delivery { path: string; body: Submission; draftId: string; revision: number }
interface Saved { draft: Draft; deliveries: Delivery[] }

const key = (kind: string, id: string) => 'delveforge.workbench.' + kind + '.' + id
const path = (id: string) => '/conversations/' + encodeURIComponent(id) + '/messages'
const blank = (): Draft => ({ id: crypto.randomUUID(), revision: 0, text: '', skills: [], limit: '' })

function load(id: string): Saved {
    const stored = sessionStorage.getItem(key('submission', id))
    if (stored) return JSON.parse(stored) as Saved
    const draft = blank()
    draft.text = sessionStorage.getItem(key('draft', id)) ?? ''
    const deliveries: Delivery[] = []
    const legacy = sessionStorage.getItem(key('outgoing', id))
    if (legacy) {
        const old = JSON.parse(legacy) as { id: string; text: string; requestLimit?: number }
        // 旧格式没有编辑版本，仍可原样重试，但不能据相同文字取得当前草稿的所有权。
        deliveries.push({ path: path(id), draftId: '', revision: -1,
            body: { requestId: old.id, text: old.text, selectedSkillIds: [], requestLimit: old.requestLimit } })
    }
    return { draft, deliveries }
}

/** 每个会话用一次 sessionStorage 写入同步草稿与交付，先冻结再发送。 */
export function useSubmission(conversation: Ref<string>) {
    const saved = shallowRef<Saved>({ draft: blank(), deliveries: [] })
    function save(id: string, next: Saved) {
        sessionStorage.setItem(key('submission', id), JSON.stringify(next))
        sessionStorage.removeItem(key('draft', id))
        sessionStorage.removeItem(key('outgoing', id))
        if (conversation.value === id) saved.value = next
    }
    watch(conversation, id => {
        saved.value = id ? load(id) : { draft: blank(), deliveries: [] }
    }, { immediate: true, flush: 'sync' })

    function edit(patch: Partial<Draft>) {
        if (!conversation.value) return
        const current = saved.value
        save(conversation.value, { ...current, draft: { ...current.draft, ...patch, owner: undefined,
            revision: current.draft.revision + 1 } })
    }
    const draft = computed({ get: () => saved.value.draft.text, set: (text: string) => edit({ text }) })
    const selectedSkillIds = computed({ get: () => saved.value.draft.skills,
        set: (skills: string[]) => edit({ skills: [...new Set(skills)].sort() }) })
    const limit = computed({ get: () => saved.value.draft.limit, set: (limit: number | '') => edit({ limit }) })
    const deliveries = computed(() => saved.value.deliveries.map(item => item.body))

    function freeze(requestLimit?: number): Delivery {
        const id = conversation.value
        const { draft: current, deliveries } = saved.value
        const previous = deliveries.find(item => item.body.requestId === current.owner && item.draftId === current.id
            && item.revision === current.revision)
        if (previous) return previous
        const requestId = crypto.randomUUID()
        const body: Submission = { requestId, text: current.text, selectedSkillIds: [...current.skills], requestLimit }
        const delivery = { path: path(id), body, draftId: current.id, revision: current.revision }
        save(id, { draft: { ...current, owner: requestId }, deliveries: [...deliveries, delivery] })
        return delivery
    }

    function clearAccepted(id: string, requestId: string) {
        const current = id === conversation.value ? saved.value : load(id)
        const target = current.deliveries.find(item => item.body.requestId === requestId)
        if (!target) return
        const draft = current.draft
        const owned = draft.owner === requestId && draft.id === target.draftId && draft.revision === target.revision
        save(id, { draft: owned ? blank() : draft,
            deliveries: current.deliveries.filter(item => item.body.requestId !== requestId) })
    }

    // 同步投影提供显式的公开关联，只有请求所有者可清理本地交付。
    function observeAccepted(id: string, message: Pick<Message, 'requestId' | 'messageId'>) {
        if (message.requestId && message.messageId) clearAccepted(id, message.requestId)
    }

    async function post(id: string, delivery: Delivery) {
        const key = delivery.body.requestId
        try {
            const ack = await request<Ack>(delivery.path, delivery.body)
            if (!ack || !Number.isSafeInteger(ack.sequence) || ack.requestId !== undefined && ack.requestId !== key) {
                throw new Error('消息确认不完整，可重试原请求')
            }
            clearAccepted(id, key)
            return ack
        } catch (e) {
            if (e instanceof HttpError && [400, 403, 404, 409].includes(e.status)) {
                // 确定拒绝后保留草稿供修正，下一次提交取得新标识。
                const current = id === conversation.value ? saved.value : load(id)
                const draft = current.draft.owner === key ? { ...current.draft, owner: undefined } : current.draft
                save(id, { draft, deliveries: current.deliveries.filter(item => item.body.requestId !== key) })
            }
            throw e
        }
    }

    function delivery(requestId: string) {
        return saved.value.deliveries.find(item => item.body.requestId === requestId)
    }
    return { draft, selectedSkillIds, limit, deliveries, freeze, post, delivery, observeAccepted }
}
