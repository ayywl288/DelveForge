<script setup lang="ts">
import { ref } from 'vue'
import Icon from '../components/NavigationIcon.vue'
import { request, type CatalogSkill } from './api'

const props = defineProps<{ conversation: string }>()
const selected = defineModel<string[]>({ required: true })
const catalog = ref<CatalogSkill[]>([]), busy = ref(false), error = ref('')
const diagnostics = ref<{ id: string; detail: string }[]>([])
async function open(event: Event) {
    if (!(event.currentTarget as HTMLDetailsElement).open) return
    busy.value = true
    error.value = ''
    try {
        const status = await request<{ skills: CatalogSkill[]; diagnostics: { id: string; detail: string }[] }>(
            '/conversations/' + encodeURIComponent(props.conversation) + '/skills/status',
        )
        catalog.value = status.skills
        diagnostics.value = status.diagnostics
    }
    catch (failure) { error.value = failure instanceof Error ? failure.message : '无法加载 Skills' }
    finally { busy.value = false }
}
function toggle(id: string) {
    selected.value = selected.value.includes(id) ? selected.value.filter(value => value !== id) : [...selected.value, id]
}
</script>
<template>
    <details class="skill-picker" @toggle="open">
        <summary><Icon name="layers" />Skills<span v-if="selected.length"> · {{ selected.length }}</span></summary>
        <div class="skill-options">
            <p v-if="busy" role="status">正在读取 Skills…</p>
            <p v-else-if="error" role="alert">{{ error }}</p>
            <p v-else-if="!catalog.length">此项目没有可用的 Skills。</p>
            <small v-for="item in diagnostics" :key="item.id">{{ item.id }} · {{ item.detail }}</small>
            <label v-for="item in catalog" :key="item.id" :title="item.path">
                <input type="checkbox" :checked="selected.includes(item.id)" @change="toggle(item.id)">
                <span>{{ item.name }} · {{ item.scope === 'project' ? '项目' : '用户' }}<small>{{ item.description }}</small></span>
            </label>
            <button v-for="id in selected.filter(value => !busy && !catalog.some(skill => skill.id === value))"
                :key="id" type="button" @click="toggle(id)">移除 {{ id }}</button>
        </div>
    </details>
</template>
<style scoped>
.skill-picker { position: relative; }
summary { cursor: pointer; display: flex; align-items: center; gap: .3rem; }
.skill-options { position: absolute; z-index: 4; bottom: 100%; left: 0; width: min(21rem, 65vw);
    max-height: 45vh; overflow: auto; padding: .8rem; border-radius: .75rem; background: var(--surface, Canvas);
    color: var(--text, CanvasText); border: 1px solid var(--border, GrayText); }
label { display: flex; gap: .5rem; align-items: flex-start; padding: .3rem; }
small { display: block; overflow-wrap: anywhere; }
</style>
