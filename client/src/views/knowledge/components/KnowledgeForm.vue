<script setup lang="ts">
import { computed, reactive, ref } from 'vue';
import { type FormInst, type FormRules, NUploadDragger, type UploadFileInfo } from 'naive-ui';
import {
  fetchCreateKnowledgeDocument,
  fetchProcessKnowledgeDocument,
  fetchUpdateKnowledgeDocument
} from '@/service/api/knowledge';
import type { KnowledgeApi } from '@/service/api/knowledge';
import { $t } from '@/locales';

interface Props {
  initialData?: KnowledgeApi.KnowledgeDocumentUpdate;
}
const props = defineProps<Props>();
const emit = defineEmits<{ saved: []; cancel: [] }>();
const formRef = ref<FormInst | null>(null);
const loading = ref(false);
const progress = ref('');
const fileList = ref<UploadFileInfo[]>([]);
const selectedFile = computed(() => fileList.value[0]?.file ?? undefined);
const formData = reactive<KnowledgeApi.KnowledgeDocumentCreate>({
  title: props.initialData?.title ?? '',
  content: props.initialData?.content ?? ''
});

const rules: FormRules = {
  title: [{ required: true, whitespace: true, message: '请输入文档标题', trigger: 'blur' }],
  content: {
    validator: () => (selectedFile.value || props.initialData ? true : new Error('请选择 PDF 或 Markdown 文件')),
    trigger: 'change'
  }
};

function handleFiles(files: UploadFileInfo[]) {
  const file = files[0]?.file;
  if (file && !/\.(pdf|md|markdown)$/i.test(file.name)) {
    window.$message?.error('仅支持 PDF 和 Markdown 文件');
    return;
  }
  if (file && file.size > 20 * 1024 * 1024) {
    window.$message?.error('文件大小不能超过 20MB');
    return;
  }
  fileList.value = files;
}

async function handleSubmit() {
  if (loading.value || !formRef.value) return;
  loading.value = true;
  try {
    const valid = await formRef.value.validate().then(
      () => true,
      () => false
    );
    if (!valid) return;
    const file = selectedFile.value;
    progress.value = file ? '保存文件' : '保存标题';
    const { data, error } = props.initialData
      ? await fetchUpdateKnowledgeDocument({ ...formData, id: props.initialData.id }, file)
      : await fetchCreateKnowledgeDocument(formData, file!);
    if (error) {
      if ((error.response?.data as { documentId?: number } | undefined)?.documentId) emit('saved');
      return;
    }
    if (file) {
      progress.value = '处理资料';
      const result = await fetchProcessKnowledgeDocument(data.id);
      if (result.error) {
        emit('saved');
        return;
      }
    }
    window.$message?.success(file ? '资料已保存，可用于问答' : '标题已更新');
    emit('saved');
  } finally {
    loading.value = false;
  }
}
</script>

<template>
  <div class="mx-auto max-w-3xl border border-gray-100 rounded-xl bg-white p-8 shadow-sm">
    <div class="mb-8 flex items-center justify-between">
      <div>
        <h2 class="text-2xl text-gray-800 font-bold">
          {{ props.initialData ? $t('page.profile.common.edit') : $t('page.profile.common.add') }}
        </h2>
      </div>
      <NButton quaternary circle :disabled="loading" @click="emit('cancel')">
        <template #icon>
          <span class="text-xl">✕</span>
        </template>
      </NButton>
    </div>

    <NForm
      ref="formRef"
      :disabled="loading"
      :model="formData"
      :rules="rules"
      label-placement="top"
      require-mark-placement="right-hanging"
    >
      <NFormItem :label="$t('page.knowledge.docTitle')" path="title">
        <NInput
          v-model:value="formData.title"
          :maxlength="500"
          :placeholder="$t('page.knowledge.docTitlePlaceholder')"
          size="large"
        />
      </NFormItem>

      <NFormItem :label="$t('page.knowledge.uploadFile')" path="content">
        <div class="w-full space-y-4">
          <NUpload
            :file-list="fileList"
            :default-upload="false"
            :max="1"
            accept=".pdf,.md,.markdown"
            :disabled="loading"
            @update:file-list="handleFiles"
          >
            <NUploadDragger>
              <p>{{ $t('page.knowledge.dragUpload') }}</p>
              <p class="mt-2 text-xs text-gray-400">{{ $t('page.knowledge.uploadTip') }}</p>
            </NUploadDragger>
          </NUpload>
        </div>
      </NFormItem>

      <div class="mt-8 flex justify-end gap-4 border-t border-gray-100 pt-6">
        <NButton size="large" :disabled="loading" @click="emit('cancel')">
          {{ $t('page.profile.common.cancel') }}
        </NButton>
        <NButton size="large" type="primary" :loading="loading" @click="handleSubmit">
          {{ loading ? progress : $t('page.profile.common.save') }}
        </NButton>
      </div>
    </NForm>
  </div>
</template>
