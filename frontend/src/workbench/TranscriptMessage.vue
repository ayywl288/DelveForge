<script setup lang="ts">
import { onUnmounted, ref } from 'vue'
import BrandSymbol from '../components/BrandSymbol.vue'
import Icon from '../components/NavigationIcon.vue'
import AssistantMarkdown from './AssistantMarkdown.vue'
import type { Message } from './api'

const props = defineProps<{ message: Message; previewLinks?: string[] }>()
const copying = ref(false)
const feedback = ref('')
let reset: number | undefined
onUnmounted(() => window.clearTimeout(reset))
async function copyReply() {
    if (copying.value || !props.message.text) return
    copying.value = true
    window.clearTimeout(reset)
    try {
        await navigator.clipboard.writeText(props.message.text)
        feedback.value = '已复制'
    } catch {
        feedback.value = '复制失败，请手动选择文本'
    } finally {
        copying.value = false
        reset = window.setTimeout(() => { feedback.value = '' }, 2500)
    }
}

function clock(value: string) {
    const date = new Date(value)
    return Number.isNaN(date.getTime()) ? '' : date.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
}
</script>
<template>
    <li class="message" :class="message.role">
        <div class="author">
            <BrandSymbol v-if="message.role === 'assistant'" />
            <strong>{{ message.role === 'assistant' ? 'DelveForge' : '你' }}</strong>
            <time :datetime="message.recorded_at">{{ clock(message.recorded_at) }}</time>
            <span v-if="message.role === 'pending'">已接收，待处理</span>
        </div>
        <template v-if="message.role === 'assistant'">
            <AssistantMarkdown :text="message.text ?? ''" />
            <a v-for="url in previewLinks" :key="url" class="preview-link" :href="url"
                target="_blank" rel="noopener noreferrer"><Icon name="external" />打开本机预览</a>
            <div v-if="message.text?.trim()" class="reply-actions">
                <button class="icon-btn" type="button" title="复制回复" aria-label="复制回复"
                    :disabled="copying" @click="copyReply">
                    <Icon :name="feedback === '已复制' ? 'check' : 'copy'" />
                </button>
                <span role="status">{{ feedback }}</span>
            </div>
        </template>
        <template v-else>
            <p>{{ message.text }}</p>
            <small v-for="skill in message.selectedSkills" :key="skill.id" class="skill-selection">
                {{ skill.name }} · {{ skill.scope === 'project' ? '项目' : '用户' }}
            </small>
        </template>
    </li>
</template>
<style scoped>
.reply-actions { display: flex; align-items: center; gap: 6px; margin-top: 4px; color: var(--muted); font-size: 12px; }
.reply-actions button:active { color: var(--accent); }
</style>
