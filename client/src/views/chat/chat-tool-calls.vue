<script setup lang="ts">
import type { ToolCallRecord } from '@/service/api/conversation.types';
import CheckIcon from '~icons/icon-park-outline/check';
import DownIcon from '~icons/icon-park-outline/down';
import ToolkitIcon from '~icons/icon-park-outline/toolkit';

const props = defineProps<{ calls: ToolCallRecord[]; streaming: boolean }>();

// 实时过程初始展开，历史记录初始折叠。后续状态更新保留用户的选择。
const initiallyOpen = props.streaming;
const statusLabels = {
  RUNNING: 'page.chat.toolInterrupted',
  SUCCESS: 'page.chat.toolSuccess',
  FAILED: 'page.chat.toolFailed',
  TIMEOUT: 'page.chat.toolTimeout',
  LIMIT_EXCEEDED: 'page.chat.toolLimit',
  CANCELLED: 'page.chat.toolCancelled'
} as const;
</script>

<template>
  <details class="tool-calls text-sm" :open="initiallyOpen">
    <summary class="flex cursor-pointer items-center gap-2 text-gray-600 dark:text-gray-300">
      <ToolkitIcon aria-hidden="true" />
      <span>{{ $t('page.chat.toolCount', { count: calls.length }) }}</span>
      <NSpin v-if="streaming && calls.some(call => call.status === 'RUNNING')" class="summary-spinner" :size="13" />
      <DownIcon class="ml-auto transition-transform" aria-hidden="true" />
    </summary>
    <ol class="mb-0 mt-2 list-none border-l border-gray-300 pl-3 space-y-2 dark:border-gray-600" aria-live="polite">
      <li v-for="call in calls" :key="call.id">
        <div class="flex items-center gap-2">
          <NSpin v-if="streaming && call.status === 'RUNNING'" :size="14" :aria-label="$t('page.chat.toolRunning')" />
          <CheckIcon
            v-else-if="call.status === 'SUCCESS'"
            class="text-green-600 dark:text-green-400"
            role="img"
            :aria-label="$t('page.chat.toolSuccess')"
          />
          <span v-else class="text-xs text-amber-700 dark:text-amber-400">{{ $t(statusLabels[call.status]) }}</span>
          <span v-if="call.name === 'read_resume'">{{ $t('page.chat.readResume') }}</span>
          <span v-else-if="call.name === 'search_knowledge'">{{ $t('page.chat.searchKnowledge') }}</span>
          <span v-else>{{ call.name }}</span>
          <span v-if="call.durationMs !== null" class="ml-auto text-xs text-gray-500 tabular-nums dark:text-gray-400">
            {{ (call.durationMs / 1000).toFixed(2) }}s
          </span>
        </div>
        <div
          v-if="call.name === 'search_knowledge' && typeof call.params.query === 'string'"
          class="mt-0.5 break-words pl-5 text-xs text-gray-500 dark:text-gray-400"
        >
          {{ call.params.query }}
        </div>
      </li>
    </ol>
  </details>
</template>

<style scoped>
.tool-calls {
  width: min(20rem, 100%);
  min-width: min(20rem, 40vw);
  overflow-wrap: anywhere;
}

summary::-webkit-details-marker,
details[open] .summary-spinner {
  display: none;
}

details[open] summary > :last-child {
  transform: rotate(180deg);
}
</style>
