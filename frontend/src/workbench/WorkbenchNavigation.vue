<script setup lang="ts">
import { computed, ref } from 'vue'
import Icon from '../components/NavigationIcon.vue'
import BrandSymbol from '../components/BrandSymbol.vue'
import { stateText, type Conversation, type Foreground, type Project } from './api'
const props = defineProps<{ projects: Project[]; conversations: Conversation[]; projectId: string; conversationId: string;
    foregrounds?: Foreground[]; mobile?: boolean }>()
const filter = ref('')
const query = computed(() => filter.value.trim().toLocaleLowerCase())
const matches = (text: string) => text.toLocaleLowerCase().includes(query.value)
const threads = computed(() => props.conversations.filter(c => matches(c.title)))
const projectRows = computed(() => {
    const owners = new Map(props.foregrounds?.map(owner => [owner.projectId, owner]))
    return props.projects.filter(p => matches(p.name) || (p.id === props.projectId && threads.value.length))
        .map(project => ({ project, owner: owners.get(project.id) }))
})
const emit = defineEmits<{ project: [id: string]; conversation: [id: string]; newProject: []; newConversation: []; settings: []; collapse: [] }>()
</script>
<template>
    <div class="navigation-content">
        <div v-if="!mobile" class="rail-brand"><span class="emblem"><BrandSymbol /></span><b>DelveForge</b>
            <button class="icon-btn" type="button" aria-label="收起侧栏" title="收起侧栏" @click="emit('collapse')"><Icon name="sidebar" /></button></div>
        <button class="new-project" type="button" @click="emit('newProject')"><Icon name="plus" />新建或导入项目</button>
        <label v-if="projects.length" class="tree-search">
            <Icon name="search" />
            <input v-model="filter" type="search" placeholder="筛选项目或对话" aria-label="筛选项目和当前项目下的对话"
                @keydown.esc.stop.prevent="filter = ''">
        </label>
        <nav class="project-tree" aria-label="项目与对话">
            <h2>项目 <span>{{ projectRows.length }}</span></h2>
            <p v-if="!projects.length" class="nav-empty">尚无项目</p>
            <p v-else-if="!projectRows.length" class="nav-empty" role="status">没有匹配的项目或对话</p>
            <div v-for="{ project: p, owner } in projectRows" :key="p.id" class="tree-group">
                <button class="project-node" :class="{ selected: p.id === projectId }" :title="p.name"
                    :aria-expanded="p.id === projectId" @click="filter = ''; emit('project', p.id)">
                    <Icon name="folder" /><span>{{ p.name }}</span>
                    <span v-if="p.id !== projectId && owner?.state === 'RUNNING'" class="run-indicator"
                        role="img" aria-label="任务正在执行" title="任务正在执行"></span>
                    <small v-else-if="owner && owner.state !== 'RUNNING'">{{ stateText[owner.state] }}</small>
                    <Icon class="disclosure" name="chevron" />
                </button>
                <div v-if="p.id === projectId" class="branches">
                    <button v-for="c in matches(p.name) ? conversations : threads" :key="c.id" class="conversation-node"
                        :title="c.title" :aria-current="c.id === conversationId ? 'page' : undefined"
                        @click="filter = ''; emit('conversation', c.id)">
                        <Icon name="conversation" /><span>{{ c.title }}</span>
                        <span v-if="owner?.state === 'RUNNING' && owner.conversationId === c.id" class="run-indicator"
                            role="img" aria-label="任务正在执行" title="任务正在执行"></span>
                    </button>
                    <button v-if="p.state === 'READY'" class="add-conversation" @click="emit('newConversation')"><Icon name="plus" />新建对话</button>
                    <small v-if="p.state !== 'READY'">{{ p.detail || p.state }}</small>
                </div>
            </div>
        </nav>
        <button type="button" class="nav-bottom" aria-label="设置" @click="emit('settings')">
            <Icon name="sliders" />设置
        </button>
    </div>
</template>
