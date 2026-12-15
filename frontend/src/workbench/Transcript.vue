<script setup lang="ts">
import { computed } from 'vue'
import ActivityDisclosure from './ActivityDisclosure.vue'
import ToolActivity from './ToolActivity.vue'
import TranscriptMessage from './TranscriptMessage.vue'
import { batchTitle, transcriptSections } from './transcriptLayout'
import type { Entry } from './activity'
import type { Run } from './api'

const props = defineProps<{ conversation: string; projectId: string; entries: Entry[]; runs: Run[] }>()
const sections = computed(() => transcriptSections(props.entries))
const states = computed(() => new Map(props.runs.map(run => [run.id, run.state])))
</script>
<template>
    <ol class="transcript" aria-label="对话消息">
        <template v-for="section in sections" :key="section.key">
            <TranscriptMessage v-if="section.kind === 'message'" :message="section.message" :preview-origins="section.previewOrigins" />
            <ActivityDisclosure v-else class="work-history" icon="activity" :tools="section.tools" :project-id="projectId"
                :title="batchTitle(section.tools)" :collapsible="section.tools.length > 1"
                :run-state="states.get(section.runId ?? '')" :initially-open="states.get(section.runId ?? '') === 'RUNNING'">
                <ToolActivity v-for="tool in section.tools" :key="tool.key" :row="tool" :conversation="conversation"
                    :project-id="projectId" :run-state="states.get(section.runId ?? '')" />
            </ActivityDisclosure>
        </template>
    </ol>
</template>
