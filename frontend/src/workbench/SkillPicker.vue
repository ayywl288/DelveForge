<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import Icon from '../components/NavigationIcon.vue'
import { request, type CatalogSkill, type SkillStatus } from './api'

const props = defineProps<{ conversation: string; submissionError?: string }>()
const selected = defineModel<string[]>({ required: true })
const catalog = ref<CatalogSkill[]>([]), busy = ref(false), error = ref('')
const diagnostics = ref<{ id: string; detail: string }[]>([])
const picker = ref<HTMLDetailsElement>()
const filter = ref('')
const shown = ref(40)
const matched = computed(() => {
    const query = filter.value.trim().toLowerCase()
    return catalog.value.filter(item => !query || selected.value.includes(item.id)
        || (item.name + ' ' + item.description).toLowerCase().includes(query))
})
const incomplete = computed(() => diagnostics.value.some(item => item.id.startsWith('scan:')))
let revision = 0
async function refresh() {
    const id = ++revision
    busy.value = true
    shown.value = 40
    error.value = ''
    catalog.value = []
    diagnostics.value = []
    try {
        const status = await request<SkillStatus>('/conversations/' + encodeURIComponent(props.conversation) + '/skills/status')
        if (id !== revision) return
        catalog.value = status.skills
        diagnostics.value = status.diagnostics
    } catch (failure) {
        if (id === revision) error.value = failure instanceof Error ? failure.message : '无法加载 Skills'
    } finally {
        if (id === revision) busy.value = false
    }
}
function open(event: Event) {
    if (!(event.currentTarget as HTMLDetailsElement).open) return
    filter.value = ''
    refresh()
}
// 明确拒绝后仍由用户决定移除或重新检查，绝不自动重发。
watch(() => props.submissionError, message => {
    if (!picker.value || !selected.value.length || !/skill/i.test(message ?? '')) return
    if (picker.value.open) refresh()
    else picker.value.open = true
})
function toggle(id: string) {
    selected.value = selected.value.includes(id) ? selected.value.filter(value => value !== id) : [...selected.value, id]
}
</script>
<template>
    <details ref="picker" class="skill-picker" @toggle="open">
        <summary><Icon name="layers" />Skills<span v-if="selected.length"> · {{ selected.length }}</span></summary>
        <div class="skill-options">
            <p v-if="busy" role="status">正在读取 Skills…</p>
            <p v-else-if="error" role="alert">{{ error }}</p>
            <p v-else-if="incomplete" role="status">目录未完整加载，仍可使用已确认的 Skills。</p>
            <p v-else-if="!catalog.length">此项目没有可用的 Skills。</p>
            <div v-for="id in selected.filter(value => !busy && !catalog.some(skill => skill.id === value))"
                :key="id" class="unavailable">
                <span>{{ id.split(':').pop() }} {{ error || incomplete ? '暂时无法确认' : '已不可用' }}</span>
                <button type="button" @click="toggle(id)">移除 {{ id.split(':').pop() }}</button>
            </div>
            <input v-if="catalog.length > 40" v-model="filter" type="search" aria-label="筛选 Skills" placeholder="搜索名称或描述">
            <p v-if="catalog.length && !matched.length">已加载的目录中没有匹配项。</p>
            <label v-for="item in matched.slice(0, shown)" :key="item.id">
                <input type="checkbox" :checked="selected.includes(item.id)" @change="toggle(item.id)">
                <span>{{ item.name }}<small>{{ item.description }}</small></span>
            </label>
            <button v-if="matched.length > shown" type="button" @click="shown += 40">显示更多</button>
            <button v-if="!busy && (selected.length || diagnostics.length || error)" type="button" @click="refresh">重新检查</button>
            <details v-if="diagnostics.length">
                <summary>不可用的 Skills（{{ diagnostics.length }}）</summary>
                <small v-for="item in diagnostics" :key="item.id">{{ item.id }} · {{ item.detail }}</small>
            </details>
        </div>
    </details>
</template>
<style scoped>
.skill-picker { position: relative; }
summary { cursor: pointer; display: flex; align-items: center; gap: .3rem; }
.skill-options { position: absolute; z-index: 4; bottom: 100%; left: 0; width: min(21rem, 65vw);
    max-height: 45vh; overflow: auto; padding: .8rem; border-radius: .75rem; background: var(--surface, Canvas);
    color: var(--ink); border: 1px solid var(--line); }
label { display: flex; gap: .5rem; align-items: flex-start; padding: .3rem; }
label span { min-width: 0; overflow-wrap: anywhere; }
.unavailable { display: flex; gap: 6px; align-items: center; flex-wrap: wrap; color: var(--warn); }
.skill-options input[type=search] { width: 100%; margin-top: 6px; }
small { color: var(--muted); display: block; overflow-wrap: anywhere; }
</style>
