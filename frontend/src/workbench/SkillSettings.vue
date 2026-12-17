<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { request, type Project, type SkillStatus } from './api'

const props = defineProps<{ project?: Project }>()
const globalPath = ref('')
const busy = ref(false)
const error = ref(''), notice = ref('')
const directories = computed(() => [
    { label: '全局', path: globalPath.value, prefix: '' },
    { label: '当前项目', path: props.project?.state === 'READY' && props.project.workcopy
        ? props.project.workcopy + '\\.agents\\skills' : '', prefix: '/projects/' + props.project?.id },
])

async function load(prefix?: string) {
    busy.value = true
    error.value = ''; notice.value = ''
    try {
        if (prefix === undefined) globalPath.value = (await request<{ path: string }>('/skills/directory')).path
        else {
            await request(prefix + '/skills/directory/open', {})
            notice.value = '已请求打开目录。如果窗口没有切到前台，请点任务栏上的资源管理器。'
        }
    } catch (failure) {
        error.value = failure instanceof Error ? failure.message : '目录不可用，请检查权限并重试'
    } finally {
        busy.value = false
    }
}
const issues = ref<SkillStatus['diagnostics']>([])
const checking = ref(false)
async function check() {
    checking.value = true
    const prefix = props.project?.state === 'READY' ? '/projects/' + props.project.id : ''
    try {
        issues.value = (await request<SkillStatus>(prefix + '/skills/status')).diagnostics ?? []
    } catch {
        issues.value = [{ id: 'skills', detail: '暂时无法检查目录' }]
    } finally {
        checking.value = false
    }
}
onMounted(async () => { await load(); await check() })
</script>
<template>
    <p>每个 Skill 使用一个同名文件夹。项目中的同名 Skill 优先。目录更改从下次任务起生效。</p>
    <section v-for="item in directories" :key="item.label" class="skill-location">
        <div>
            <strong>{{ item.label }}</strong>
            <code v-if="item.path">{{ item.path }}</code>
            <p v-else class="muted">{{ item.prefix ? '请选择已就绪的项目。' : busy ? '正在读取目录…' : '未取得目录。' }}</p>
        </div>
        <button v-if="item.path" type="button" :disabled="busy" :aria-label="'打开' + item.label + '目录'"
            @click="load(item.prefix)">打开目录</button>
        <button v-else-if="!item.prefix && !busy" type="button" @click="load()">重试</button>
    </section>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="notice" role="status">{{ notice }}</p>
    <p class="muted">首次打开会创建目录。将以下内容保存为目录中的 review/SKILL.md（UTF-8）。</p>
    <pre>---
name: review
description: 检查代码改动
---
阅读改动，按严重程度列出问题并标注文件和行号。</pre>
    <button type="button" :disabled="checking" @click="check">{{ checking ? '正在检查…' : '重新检查目录' }}</button>
    <ul v-if="issues.length" aria-label="Skills 目录问题">
        <li v-for="issue in issues" :key="issue.id"><code>{{ issue.id.split(':').pop() }}</code> · {{ issue.detail }}</li>
    </ul>
</template>
<style scoped>
.skill-location {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    border-block-end: 1px solid var(--line);
    padding-block: 16px;
}
.skill-location div { flex: 1 1 15rem; min-width: 0; }
code, pre { display: block; overflow-wrap: anywhere; white-space: pre-wrap; }
code { margin-top: 6px; color: var(--muted); }
pre { padding: 16px; background: var(--rail); border-radius: 8px; }
[role="alert"] { color: var(--bad); }
</style>
