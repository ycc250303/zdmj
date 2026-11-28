import { computed, ref, toRaw } from 'vue';
import { defineStore } from 'pinia';
import {
  type ResumeApi,
  fetchConfirmResumeImport,
  fetchGetMyResumeContent,
  fetchSaveResumeSection
} from '@/service/api/resume';
import { $t } from '@/locales';
import {
  type ResumeContentDraft,
  buildDraftFromImportResult,
  buildSaveRequest,
  buildSectionRequest,
  cloneResumeForEdit,
  createEmptyAward,
  createEmptyCareer,
  createEmptyEducation,
  createEmptyProject,
  createEmptySkill,
  draftToPreview
} from '@/views/resume-import/utils/resumeDraft';

export const useResumeStore = defineStore('resume', () => {
  const resume = ref<ResumeApi.ResumeContentDTO | null>(null);
  const draft = ref<ResumeContentDraft | null>(null);
  const isLoading = ref(false);
  const isSaving = ref(false);

  const activeSection = ref<ResumeApi.ResumeSection | null>(null);
  const activeItemKey = ref<string | null>(null);
  let editSnapshot: ResumeContentDraft | null = null;
  const isImportPreview = ref(false);
  const importWarnings = ref<string[]>([]);
  const isEditing = computed(() => activeSection.value !== null);
  const preview = computed(() => (draft.value ? draftToPreview(draft.value) : resume.value));

  async function load() {
    isLoading.value = true;
    try {
      const { data, error } = await fetchGetMyResumeContent();
      if (error || !data) {
        window.$message?.error($t('page.resumeImport.loadFail'));
        return false;
      }
      resume.value = data;
      draft.value = cloneResumeForEdit(data);
      finishSectionEdit();
      isImportPreview.value = false;
      return true;
    } finally {
      isLoading.value = false;
    }
  }

  function canBeginEdit() {
    if (isSaving.value) return false;
    if (activeSection.value) {
      window.$message?.warning($t('page.resumeImport.savePendingFirst'));
      return false;
    }
    return Boolean(resume.value && draft.value);
  }

  function beginEdit(section: ResumeApi.ResumeSection, itemKey: string | null = null) {
    if (!canBeginEdit()) return false;
    if (!isImportPreview.value) draft.value = cloneResumeForEdit(resume.value!);
    editSnapshot = structuredClone(toRaw(draft.value!));
    activeSection.value = section;
    activeItemKey.value = itemKey;
    return true;
  }

  function addItem(section: Exclude<ResumeApi.ResumeSection, 'personalInfo'>) {
    if (!beginEdit(section)) return;
    // 保留各栏目类型，新增条目在保存或取消前独占编辑状态。
    switch (section) {
      case 'skills':
        draft.value!.skills.push(createEmptySkill());
        break;
      case 'educations':
        draft.value!.educations.push(createEmptyEducation());
        break;
      case 'careers':
        draft.value!.careers.push(createEmptyCareer());
        break;
      case 'projects':
        draft.value!.projects.push(createEmptyProject());
        break;
      case 'awards':
        draft.value!.awards.push(createEmptyAward());
        break;
      default:
        throw new Error(`Unknown section: ${section}`);
    }
    const { _key: newItemKey } = draft.value![section].at(-1)!;
    activeItemKey.value = newItemKey;
  }

  function finishSectionEdit() {
    activeSection.value = null;
    activeItemKey.value = null;
    editSnapshot = null;
  }

  function cancelSection() {
    if (isSaving.value || !editSnapshot) return;
    draft.value = editSnapshot;
    finishSectionEdit();
  }

  async function removeItem(section: Exclude<ResumeApi.ResumeSection, 'personalInfo'>, itemKey: string) {
    if (!beginEdit(section, itemKey)) return false;
    const items = draft.value![section];
    const index = items.findIndex(({ _key: key }) => key === itemKey);
    if (index < 0) throw new Error('Resume item does not exist');
    items.splice(index, 1);
    const saved = await saveSection(section);
    if (!saved) cancelSection();
    return saved;
  }

  function cancelEdit() {
    if (isSaving.value) return;
    draft.value = resume.value ? cloneResumeForEdit(resume.value) : null;
    finishSectionEdit();
    isImportPreview.value = false;
    importWarnings.value = [];
  }

  function notifyInvalidDraft(err: unknown) {
    const code = err instanceof Error ? err.message : '';
    const messages: Record<string, string> = {
      skillIncomplete: $t('page.resumeImport.skillIncomplete'),
      educationIncomplete: $t('page.resumeImport.educationIncomplete'),
      careerIncomplete: $t('page.resumeImport.careerIncomplete'),
      projectIncomplete: $t('page.resumeImport.projectIncomplete'),
      awardIncomplete: $t('page.resumeImport.awardIncomplete')
    };
    window.$message?.warning(messages[code] ?? $t('page.resumeImport.saveFail'));
  }

  async function saveSection(section: ResumeApi.ResumeSection) {
    if (!draft.value || activeSection.value !== section || isSaving.value) return false;
    let payload: ResumeApi.ResumeSectionPayloads[typeof section];
    try {
      payload = buildSectionRequest(draft.value, section, activeItemKey.value ?? undefined);
    } catch (err) {
      notifyInvalidDraft(err);
      return false;
    }
    if (isImportPreview.value) {
      finishSectionEdit();
      return true;
    }
    isSaving.value = true;
    try {
      const { data, error } = await fetchSaveResumeSection(section, payload);
      if (error || !data) return false;
      resume.value = data;
      draft.value = cloneResumeForEdit(data);
      finishSectionEdit();
      window.$message?.success($t('page.resumeImport.saveSuccess'));
      return true;
    } finally {
      isSaving.value = false;
    }
  }

  function previewParsed(parsed: ResumeApi.ResumeImportParseResult) {
    if (!resume.value || isSaving.value) return;
    draft.value = buildDraftFromImportResult(resume.value, parsed);
    finishSectionEdit();
    isImportPreview.value = true;
    importWarnings.value = parsed.warnings ?? [];
  }

  async function confirmImport() {
    if (!draft.value || !isImportPreview.value || isSaving.value) return false;
    if (activeSection.value) {
      window.$message?.warning($t('page.resumeImport.savePendingFirst'));
      return false;
    }
    let payload: ResumeApi.ResumeContentSaveRequest;
    try {
      payload = buildSaveRequest(draft.value);
    } catch (err) {
      notifyInvalidDraft(err);
      return false;
    }
    isSaving.value = true;
    try {
      const { data, error } = await fetchConfirmResumeImport(payload);
      if (error || !data) return false;
      resume.value = data;
      draft.value = cloneResumeForEdit(data);
      isImportPreview.value = false;
      importWarnings.value = [];
      window.$message?.success($t('page.resumeImport.applySuccess'));
      return true;
    } finally {
      isSaving.value = false;
    }
  }

  return {
    resume,
    draft,
    preview,
    isLoading,
    isSaving,
    isEditing,
    load,
    beginEdit,
    cancelEdit,
    activeSection,
    activeItemKey,
    addItem,
    removeItem,
    cancelSection,
    isImportPreview,
    importWarnings,
    saveSection,
    previewParsed,
    confirmImport
  };
});
