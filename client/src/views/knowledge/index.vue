<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue';
import {
  fetchDeleteKnowledgeDocument,
  fetchDownloadKnowledgeDocument,
  fetchGetKnowledgeDocumentList,
  fetchProcessKnowledgeDocument
} from '@/service/api/knowledge';
import type { KnowledgeApi } from '@/service/api/knowledge';
import { $t } from '@/locales';
import KnowledgeForm from './components/KnowledgeForm.vue';

const isEditing = ref(false);
const knowledgeList = ref<KnowledgeApi.KnowledgeDocumentDTO[]>([]);
const currentEditData = ref<KnowledgeApi.KnowledgeDocumentUpdate | undefined>(undefined);
const loading = ref(true);
const downloadingId = ref<number | null>(null);
const retryingId = ref<number | null>(null);

const pagination = reactive({
  page: 1,
  limit: 20,
  total: 0
});

// 向量化状态映射
const embeddingStatusLabels = computed<
  Record<string, { text: string; type: 'success' | 'warning' | 'error' | 'default'; icon: string }>
>(() => ({
  PENDING: { text: $t('page.knowledge.embeddingPending'), type: 'default', icon: '🕐' },
  RUNNING: { text: $t('page.knowledge.embeddingRunning'), type: 'warning', icon: '⏳' },
  SUCCESS: { text: $t('page.knowledge.embeddingSuccess'), type: 'success', icon: '✅' },
  FAILED: { text: $t('page.knowledge.embeddingFailed'), type: 'error', icon: '⚠️' }
}));

// 获取向量化状态显示
function getEmbeddingStatus(item: KnowledgeApi.KnowledgeDocumentDTO) {
  if (item.fileStatus === 0) return { text: '正在保存', type: 'warning' as const, icon: '⏳' };
  if (item.fileStatus === 3) return { text: '删除尚未完成', type: 'warning' as const, icon: '⏳' };
  if (item.metadata.canRestoreOriginal) return { text: '替换失败', type: 'error' as const, icon: '⚠️' };
  if (item.metadata.cleanupPending) return { text: '旧文件待清理', type: 'warning' as const, icon: '⚠️' };
  if (item.fileStatus === 2) return { text: '文件保存失败', type: 'error' as const, icon: '⚠️' };
  if (item.metadata.processingPending) return { text: '新文件待处理', type: 'warning' as const, icon: '⏳' };
  if (item.metadata.replacing) return { text: '正在替换', type: 'warning' as const, icon: '⏳' };
  const status = item.embeddingStatus || 'PENDING';
  return embeddingStatusLabels.value[status] || embeddingStatusLabels.value.PENDING;
}

async function loadData() {
  loading.value = true;
  try {
    const { data, error } = await fetchGetKnowledgeDocumentList({
      page: pagination.page,
      limit: pagination.limit
    });

    if (!error && data) {
      knowledgeList.value = data.list;
      pagination.total = data.total;
      pagination.page = data.page;
      pagination.limit = data.limit;
    }
  } finally {
    loading.value = false;
  }
}

function handleAddNew() {
  currentEditData.value = undefined;
  isEditing.value = true;
}

function handleEdit(item: KnowledgeApi.KnowledgeDocumentUpdate) {
  currentEditData.value = { ...item };
  isEditing.value = true;
}

async function handleDelete(id: number) {
  const { error } = await fetchDeleteKnowledgeDocument(id);
  if (!error) {
    window.$message?.success($t('page.knowledge.deleteSuccess'));
    loadData();
  }
}

function formatEmbeddedAt(value: string | null) {
  if (!value) return '—';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString('zh-CN');
}

function processLabel(item: KnowledgeApi.KnowledgeDocumentDTO) {
  if (item.fileStatus === 3) return '';
  if (item.metadata.canRestoreOriginal) return '恢复原件';
  if (item.metadata.cleanupPending) return '清理旧文件';
  if (item.metadata.processingPending) return '继续替换';
  if (item.metadata.replacing || item.fileStatus !== 1) return '';
  if (item.embeddingStatus === 'PENDING') return '处理资料';
  return item.embeddingStatus === 'FAILED' ? '重新处理' : '';
}

async function handleDownload(item: KnowledgeApi.KnowledgeDocumentDTO) {
  downloadingId.value = item.id;
  try {
    const { data, error } = await fetchDownloadKnowledgeDocument(item.id);
    if (error || !data) return;
    const url = URL.createObjectURL(data);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = String(item.metadata.fileName || item.title);
    document.body.appendChild(anchor);
    anchor.click();
    anchor.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  } finally {
    downloadingId.value = null;
  }
}

async function handleRetry(item: KnowledgeApi.KnowledgeDocumentDTO) {
  if (retryingId.value !== null) return;
  retryingId.value = item.id;
  try {
    const { error } = await fetchProcessKnowledgeDocument(item.id);
    if (!error) window.$message?.success('文档处理成功');
    await loadData();
  } finally {
    retryingId.value = null;
  }
}

function handlePageChange(page: number) {
  pagination.page = page;
  loadData();
}

function onSaved() {
  isEditing.value = false;
  loadData();
}

onMounted(loadData);
</script>

<template>
  <div class="h-full overflow-y-auto bg-gray-50 p-6 dark:bg-dark-100">
    <div v-if="!isEditing" class="mx-auto max-w-5xl">
      <!-- 标题栏 -->
      <div class="mb-6 flex items-center justify-between">
        <h1 class="text-2xl text-gray-800 font-bold dark:text-gray-200">{{ $t('page.knowledge.title') }}</h1>
        <NButton type="primary" @click="handleAddNew">
          <template #icon>
            <span>+</span>
          </template>
          {{ $t('page.knowledge.addBtn') }}
        </NButton>
      </div>

      <!-- 列表区域 -->
      <NSpin :show="loading">
        <!-- 骨架屏加载 -->
        <template v-if="loading">
          <div
            v-for="i in 5"
            :key="i"
            class="mb-4 border border-gray-100 rounded-xl bg-white p-6 shadow-sm dark:border-gray-700 dark:bg-dark-200"
          >
            <NSkeleton height="24px" width="60%" class="mb-4" />
            <NSkeleton height="16px" width="40%" class="mb-2" />
            <NSkeleton height="16px" width="80%" />
          </div>
        </template>

        <!-- 空状态 -->
        <div
          v-else-if="knowledgeList.length === 0"
          class="border border-gray-100 rounded-xl bg-white py-20 text-center shadow-sm dark:border-gray-700 dark:bg-dark-200"
        >
          <span class="mx-auto mb-4 text-6xl text-gray-300">📖</span>
          <p class="mb-6 text-gray-500 dark:text-gray-400">{{ $t('page.profile.common.empty') }}</p>
          <NButton type="primary" @click="handleAddNew">
            <template #icon>
              <span>+</span>
            </template>
            {{ $t('page.knowledge.createFirst') }}
          </NButton>
        </div>

        <div v-else class="flex flex-col gap-4">
          <NCard
            v-for="item in knowledgeList"
            :key="item.id"
            hoverable
            class="border-gray-100 rounded-lg shadow-sm dark:border-gray-700"
          >
            <div class="flex items-start justify-between">
              <div class="flex-1">
                <div class="mb-2 flex items-center gap-3">
                  <span class="text-2xl text-blue-500">📘</span>
                  <h3 class="text-lg text-gray-800 font-bold dark:text-gray-200">{{ item.title }}</h3>
                  <NTag :type="getEmbeddingStatus(item).type" size="small">
                    <template #icon>
                      {{ getEmbeddingStatus(item).icon }}
                    </template>
                    {{ getEmbeddingStatus(item).text }}
                  </NTag>
                </div>
                <div class="mb-3 flex items-center gap-4 text-xs text-gray-400 dark:text-gray-500">
                  <span class="max-w-lg truncate">
                    <span class="mr-1">🔗</span>
                    {{ item.metadata.fileName || item.title }}
                  </span>
                  <span class="shrink-0 text-gray-500 dark:text-gray-400">
                    {{ $t('page.knowledge.lastVectorTime') }}：{{ formatEmbeddedAt(item.lastEmbeddedAt) }}
                  </span>
                </div>
                <div v-if="item.lastError" class="mt-2 text-xs text-red-500">
                  <span class="mr-1">⚠️</span>
                  {{ item.lastError }}
                </div>
              </div>
              <div class="ml-4 flex gap-2">
                <NButton
                  size="small"
                  tertiary
                  type="primary"
                  :disabled="item.fileStatus !== 1"
                  :loading="downloadingId === item.id"
                  @click="handleDownload(item)"
                >
                  {{ $t('page.knowledge.downloadFile') }}
                </NButton>
                <NButton
                  v-if="processLabel(item)"
                  :disabled="retryingId !== null"
                  size="small"
                  secondary
                  :loading="retryingId === item.id"
                  @click="handleRetry(item)"
                >
                  {{ processLabel(item) }}
                </NButton>
                <NButton
                  size="small"
                  secondary
                  :disabled="
                    item.fileStatus !== 1 ||
                    item.metadata.replacing ||
                    item.metadata.canRestoreOriginal ||
                    item.metadata.cleanupPending
                  "
                  @click="handleEdit(item)"
                >
                  {{ $t('page.profile.common.edit') }}
                </NButton>
                <NPopconfirm @positive-click="handleDelete(item.id)">
                  <template #trigger>
                    <NButton
                      size="small"
                      type="error"
                      ghost
                      :disabled="item.fileStatus === 0 || item.metadata.replacing"
                    >
                      {{ $t('page.profile.common.delete') }}
                    </NButton>
                  </template>
                  {{ $t('page.profile.common.confirmDelete') }}
                </NPopconfirm>
              </div>
            </div>
          </NCard>
        </div>

        <!-- 分页 -->
        <div v-if="pagination.total > pagination.limit" class="mt-6 flex justify-end">
          <NPagination
            v-model:page="pagination.page"
            :page-size="pagination.limit"
            :item-count="pagination.total"
            @update:page="handlePageChange"
          />
        </div>
      </NSpin>
    </div>

    <!-- 编辑表单 -->
    <div v-else class="py-4">
      <KnowledgeForm :initial-data="currentEditData" @saved="onSaved" @cancel="isEditing = false" />
    </div>
  </div>
</template>
