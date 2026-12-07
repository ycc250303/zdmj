<script setup lang="ts">
import { onMounted, ref } from 'vue';
import type { UploadCustomRequestOptions, UploadFileInfo, UploadInst } from 'naive-ui';
import { fetchParseResumeImportFile } from '@/service/api/resume';
import { useResumeStore } from '@/store/modules/resume';
import { useLlmConfigGuard } from '@/composables/useLlmConfigGuard';
import { $t } from '@/locales';
import ResumeEditPanel from './components/ResumeEditPanel.vue';

defineOptions({ name: 'ResumeImport' });

const { ensureLlmConfigured, handleLlmConfigError, checkingLlmConfig } = useLlmConfigGuard();

const resumeStore = useResumeStore();
const importing = ref(false);
const uploadRef = ref<UploadInst | null>(null);

async function openResumeUpload() {
  if (checkingLlmConfig.value || !(await ensureLlmConfigured())) return;
  uploadRef.value?.openOpenFileDialog();
}
const uploadFileList = ref<UploadFileInfo[]>([]);

async function handlePdfUpload({ file, onFinish, onError }: UploadCustomRequestOptions) {
  const fail = onError ?? (() => undefined);
  const finish = onFinish ?? (() => undefined);
  const fileObj = file.file;
  if (!fileObj) {
    fail();
    return;
  }
  if (!fileObj.name.toLowerCase().endsWith('.pdf')) {
    window.$message?.warning($t('page.resumeImport.pdfOnly'));
    fail();
    return;
  }

  importing.value = true;
  try {
    const { data: parseData, error: parseError } = await fetchParseResumeImportFile(fileObj);
    if (handleLlmConfigError(parseError)) {
      fail();
      return;
    }
    if (parseError || !parseData) {
      window.$message?.error($t('page.resumeImport.parseFail'));
      fail();
      return;
    }

    resumeStore.previewParsed(parseData);
    uploadFileList.value = [];
    finish();
  } catch {
    window.$message?.error($t('page.resumeImport.parseFail'));
    fail();
  } finally {
    importing.value = false;
  }
}

onMounted(() => {
  resumeStore.load();
});
</script>

<template>
  <div class="h-full min-h-[calc(100vh-120px)] flex flex-col bg-slate-50/80">
    <div class="shrink-0 border-b border-slate-200 bg-white px-6 py-4">
      <div class="flex flex-wrap items-start justify-between gap-4">
        <div>
          <h1 class="text-xl text-slate-800 font-bold">{{ $t('page.resumeImport.title') }}</h1>
          <p class="mt-1 text-sm text-slate-500">{{ $t('page.resumeImport.subtitle') }}</p>
        </div>
        <div v-if="resumeStore.isImportPreview" class="flex shrink-0 items-center gap-2">
          <NButton type="primary" :loading="resumeStore.isSaving" @click="resumeStore.confirmImport">
            {{ $t('page.resumeImport.applyToResume') }}
          </NButton>
          <NButton :disabled="resumeStore.isSaving" @click="resumeStore.cancelEdit">
            {{ $t('page.resumeImport.cancelEdit') }}
          </NButton>
        </div>
      </div>
    </div>

    <NSpin :show="resumeStore.isLoading" class="min-h-0 flex-1">
      <main class="h-full min-h-[560px] overflow-auto p-6">
        <NAlert v-if="resumeStore.isImportPreview" type="warning" class="mb-4">
          {{ $t('page.resumeImport.previewHint') }}
          <div v-for="warning in resumeStore.importWarnings" :key="warning">{{ warning }}</div>
        </NAlert>
        <template v-if="resumeStore.resume && resumeStore.draft">
          <div
            v-if="!resumeStore.isImportPreview"
            class="mx-auto mb-4 max-w-3xl border border-slate-200 rounded-2xl bg-white p-4 shadow-sm"
          >
            <div class="mb-3 text-sm text-slate-700 font-medium">{{ $t('page.resumeImport.uploadSection') }}</div>
            <NUpload
              ref="uploadRef"
              v-model:file-list="uploadFileList"
              accept=".pdf,application/pdf"
              :max="1"
              :disabled="importing || resumeStore.isSaving || resumeStore.isEditing"
              :custom-request="handlePdfUpload"
              :on-before-upload="ensureLlmConfigured"
            >
              <NButton
                type="primary"
                :loading="importing || checkingLlmConfig"
                :disabled="resumeStore.isSaving || resumeStore.isEditing"
                @click.stop="openResumeUpload"
              >
                {{ importing ? $t('page.resumeImport.parsing') : $t('page.resumeImport.uploadPdf') }}
              </NButton>
            </NUpload>
            <p class="mt-3 text-xs text-slate-400 leading-relaxed">{{ $t('page.resumeImport.uploadTip') }}</p>
          </div>
          <ResumeEditPanel
            v-model:draft="resumeStore.draft"
            :show-hint="false"
            :active-section="resumeStore.activeSection"
            :active-item-key="resumeStore.activeItemKey"
            :saving="resumeStore.isSaving || importing"
            @edit="resumeStore.beginEdit"
            @add="resumeStore.addItem"
            @remove="resumeStore.removeItem"
            @save="resumeStore.saveSection"
            @cancel="resumeStore.cancelSection"
          />
        </template>
        <NEmpty v-else-if="!resumeStore.isLoading" class="py-24" :description="$t('page.resumeImport.loadFail')" />
      </main>
    </NSpin>
  </div>
</template>
