<script setup lang="ts">
import { computed } from 'vue';
import DOMPurify from 'dompurify';
import type { ResumeApi } from '@/service/api/resume';
import { $t } from '@/locales';
import type { DraftAward, DraftCareer, DraftEducation, DraftProject, ResumeContentDraft } from '../utils/resumeDraft';

defineOptions({ name: 'ResumeEditPanel' });

const draft = defineModel<ResumeContentDraft>('draft', { required: true });

withDefaults(
  defineProps<{
    showHint?: boolean;
    activeItemKey?: string | null;
    activeSection?: ResumeApi.ResumeSection | null;
    saving?: boolean;
  }>(),
  { showHint: true, activeSection: null, activeItemKey: null, saving: false }
);

const emit = defineEmits<{
  edit: [section: ResumeApi.ResumeSection, itemKey?: string];
  add: [section: Exclude<ResumeApi.ResumeSection, 'personalInfo'>];
  remove: [section: Exclude<ResumeApi.ResumeSection, 'personalInfo'>, itemKey: string];
  save: [section: ResumeApi.ResumeSection];
  cancel: [];
}>();

const degreeOptions = computed(() => [
  { label: $t('page.profile.education.degrees.phd'), value: 1 },
  { label: $t('page.profile.education.degrees.master'), value: 2 },
  { label: $t('page.profile.education.degrees.bachelor'), value: 3 },
  { label: $t('page.profile.education.degrees.associate'), value: 4 },
  { label: $t('page.profile.education.degrees.highSchool'), value: 5 },
  { label: $t('page.profile.education.degrees.other'), value: 6 }
]);

function dateStrToTs(str: string | undefined): number | null {
  if (!str) return null;
  const d = new Date(str);
  return Number.isNaN(d.getTime()) ? null : d.getTime();
}

function tsToDateStr(ts: number | null): string {
  if (!ts) return '';
  const d = new Date(ts);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

function bindDate<T extends object>(item: T, field: keyof T) {
  return computed({
    get: () => dateStrToTs(item[field] as string | undefined),
    set: (value: number | null) => {
      item[field] = (tsToDateStr(value) || undefined) as T[keyof T];
    }
  });
}

function eduStart(item: DraftEducation) {
  return bindDate(item, 'startDate');
}

function eduEnd(item: DraftEducation) {
  return bindDate(item, 'endDate');
}

function careerStart(item: DraftCareer) {
  return bindDate(item, 'startDate');
}

function careerEnd(item: DraftCareer) {
  return bindDate(item, 'endDate');
}

function projectStart(item: DraftProject) {
  return bindDate(item, 'startDate');
}

function projectEnd(item: DraftProject) {
  return bindDate(item, 'endDate');
}

function awardDateBind(item: DraftAward) {
  return bindDate(item, 'awardDate');
}

function formatRange(start?: string, end?: string) {
  if (!start) return '—';
  return `${start.slice(0, 7)} ~ ${end ? end.slice(0, 7) : $t('page.profile.common.present')}`;
}

function degreeLabel(value: number) {
  return degreeOptions.value.find(option => option.value === value)?.label ?? '—';
}
</script>

<template>
  <div class="mx-auto max-w-3xl">
    <NAlert v-if="showHint" type="info" class="mb-4" :show-icon="false">{{ $t('page.resumeImport.editHint') }}</NAlert>
    <NCard class="rounded-2xl shadow-sm">
      <section data-section="personalInfo" class="mb-8">
        <header class="mb-4 flex items-center justify-between gap-3 border-b border-slate-200 pb-3">
          <h3 class="border-l-4 border-primary pl-3 text-base font-semibold">
            {{ $t('page.profile.basicInfo.title') }}
          </h3>
          <div class="flex shrink-0 gap-2">
            <template v-if="activeSection === 'personalInfo'">
              <NButton size="small" text :disabled="saving" @click="emit('cancel')">
                {{ $t('page.resumeImport.cancelEdit') }}
              </NButton>
              <NButton size="small" text type="primary" :loading="saving" @click="emit('save', 'personalInfo')">
                {{ $t('page.resumeImport.save') }}
              </NButton>
            </template>
            <NButton v-else size="small" text type="primary" :disabled="saving" @click="emit('edit', 'personalInfo')">
              {{ $t('page.resumeImport.edit') }}
            </NButton>
          </div>
        </header>
        <div v-if="activeSection === 'personalInfo'">
          <NForm :disabled="saving" :show-feedback="false">
            <NGrid :cols="2" :x-gap="12">
              <NGridItem>
                <NFormItem :label="$t('page.profile.basicInfo.name')">
                  <NInput
                    v-model:value="draft.personalInfo.name"
                    :placeholder="$t('page.profile.basicInfo.namePlaceholder')"
                  />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.profile.basicInfo.phone')">
                  <NInput
                    v-model:value="draft.personalInfo.phone"
                    :placeholder="$t('page.profile.basicInfo.phonePlaceholder')"
                  />
                </NFormItem>
              </NGridItem>
              <NGridItem :span="2">
                <NFormItem :label="$t('page.profile.basicInfo.homepageUrl')">
                  <NInput
                    v-model:value="draft.personalInfo.homepageUrl"
                    :placeholder="$t('page.profile.basicInfo.homepageUrlPlaceholder')"
                  />
                </NFormItem>
              </NGridItem>
              <NGridItem :span="2">
                <NFormItem :label="$t('page.profile.basicInfo.preferredWorkCity')">
                  <NInput
                    v-model:value="draft.personalInfo.preferredWorkCity"
                    :placeholder="$t('page.profile.basicInfo.preferredWorkCityPlaceholder')"
                  />
                </NFormItem>
              </NGridItem>
            </NGrid>
          </NForm>
        </div>
        <div v-else class="grid grid-cols-1 gap-3 text-sm text-slate-600 sm:grid-cols-2">
          <div>{{ $t('page.profile.basicInfo.name') }}：{{ draft.personalInfo.name || '—' }}</div>
          <div>{{ $t('page.profile.basicInfo.phone') }}：{{ draft.personalInfo.phone || '—' }}</div>
          <div class="break-all">
            {{ $t('page.profile.basicInfo.homepageUrl') }}：{{ draft.personalInfo.homepageUrl || '—' }}
          </div>
          <div>
            {{ $t('page.profile.basicInfo.preferredWorkCity') }}：{{ draft.personalInfo.preferredWorkCity || '—' }}
          </div>
        </div>
      </section>

      <section data-section="educations" class="mb-8 last:mb-0">
        <h3 class="mb-4 border-b border-slate-200 pb-3">
          <span class="border-l-4 border-primary pl-3 text-base font-semibold">{{ $t('page.resume.education') }}</span>
        </h3>
        <NEmpty
          v-if="!draft.educations.length"
          size="small"
          :description="$t('page.resumeImport.noSection')"
          class="py-4"
        />
        <article
          v-for="(edu, index) in draft.educations"
          :key="edu._key"
          :data-item-key="edu._key"
          class="mb-4 border border-slate-100 rounded-lg p-4"
        >
          <header class="mb-4 flex items-start justify-between gap-3">
            <h4 class="min-w-0 break-words text-slate-800 font-medium">
              {{ edu.school || `${$t('page.resume.education')} ${index + 1}` }}
            </h4>
            <div class="flex shrink-0 gap-4" data-item-actions>
              <template v-if="activeSection === 'educations' && activeItemKey === edu._key">
                <NButton size="small" text :disabled="saving" @click="emit('cancel')">
                  {{ $t('page.resumeImport.cancelEdit') }}
                </NButton>
                <NButton size="small" text type="primary" :loading="saving" @click="emit('save', 'educations')">
                  {{ $t('page.resumeImport.save') }}
                </NButton>
              </template>
              <template v-else>
                <NPopconfirm
                  :disabled="saving || activeSection !== null"
                  @positive-click="emit('remove', 'educations', edu._key)"
                >
                  <template #trigger>
                    <NButton size="small" text :disabled="saving || activeSection !== null">
                      {{ $t('page.resume.delete') }}
                    </NButton>
                  </template>
                  {{ $t('page.resume.confirmDeleteEdu') }}
                </NPopconfirm>
                <NButton
                  size="small"
                  text
                  type="primary"
                  :disabled="saving"
                  @click="emit('edit', 'educations', edu._key)"
                >
                  {{ $t('page.resumeImport.edit') }}
                </NButton>
              </template>
            </div>
          </header>
          <NForm
            v-if="activeSection === 'educations' && activeItemKey === edu._key"
            :disabled="saving"
            :show-feedback="false"
          >
            <NGrid :cols="2" :x-gap="12">
              <NGridItem>
                <NFormItem :label="$t('page.resume.school')" required>
                  <NInput v-model:value="edu.school" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.major')" required>
                  <NInput v-model:value="edu.major" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.degree')" required>
                  <NSelect v-model:value="edu.degree" :options="degreeOptions" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.gpa')">
                  <NInput v-model:value="edu.gpa" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.startDate')" required>
                  <NDatePicker
                    :value="eduStart(edu).value"
                    type="date"
                    clearable
                    class="w-full"
                    @update:value="eduStart(edu).value = $event"
                  />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.endDate')">
                  <NDatePicker
                    :value="eduEnd(edu).value"
                    type="date"
                    clearable
                    class="w-full"
                    @update:value="eduEnd(edu).value = $event"
                  />
                </NFormItem>
              </NGridItem>
            </NGrid>
          </NForm>
          <div v-else>
            <div class="grid grid-cols-1 gap-3 text-sm text-slate-600 sm:grid-cols-2">
              <div>{{ $t('page.resume.school') }}：{{ edu.school }}</div>
              <div>{{ $t('page.resume.major') }}：{{ edu.major }}</div>
              <div>{{ $t('page.resume.degree') }}：{{ degreeLabel(edu.degree) }}</div>
              <div>{{ $t('page.resume.gpa') }}：{{ edu.gpa || '—' }}</div>
              <div class="sm:col-span-2">{{ formatRange(edu.startDate, edu.endDate) }}</div>
            </div>
          </div>
        </article>
        <NButton :disabled="saving" dashed block @click="emit('add', 'educations')">
          + {{ $t('page.resume.addEducation') }}
        </NButton>
      </section>

      <section data-section="careers" class="mb-8 last:mb-0">
        <h3 class="mb-4 border-b border-slate-200 pb-3">
          <span class="border-l-4 border-primary pl-3 text-base font-semibold">{{ $t('page.resume.experience') }}</span>
        </h3>
        <NEmpty
          v-if="!draft.careers.length"
          size="small"
          :description="$t('page.resumeImport.noSection')"
          class="py-4"
        />
        <article
          v-for="(career, index) in draft.careers"
          :key="career._key"
          :data-item-key="career._key"
          class="mb-4 border border-slate-100 rounded-lg p-4"
        >
          <header class="mb-4 flex items-start justify-between gap-3">
            <h4 class="min-w-0 break-words text-slate-800 font-medium">
              {{ career.company || `${$t('page.resume.experience')} ${index + 1}` }}
            </h4>
            <div class="flex shrink-0 gap-4" data-item-actions>
              <template v-if="activeSection === 'careers' && activeItemKey === career._key">
                <NButton size="small" text :disabled="saving" @click="emit('cancel')">
                  {{ $t('page.resumeImport.cancelEdit') }}
                </NButton>
                <NButton size="small" text type="primary" :loading="saving" @click="emit('save', 'careers')">
                  {{ $t('page.resumeImport.save') }}
                </NButton>
              </template>
              <template v-else>
                <NPopconfirm
                  :disabled="saving || activeSection !== null"
                  @positive-click="emit('remove', 'careers', career._key)"
                >
                  <template #trigger>
                    <NButton size="small" text :disabled="saving || activeSection !== null">
                      {{ $t('page.resume.delete') }}
                    </NButton>
                  </template>
                  {{ $t('page.resume.confirmDeleteCareer') }}
                </NPopconfirm>
                <NButton
                  size="small"
                  text
                  type="primary"
                  :disabled="saving"
                  @click="emit('edit', 'careers', career._key)"
                >
                  {{ $t('page.resumeImport.edit') }}
                </NButton>
              </template>
            </div>
          </header>
          <NForm
            v-if="activeSection === 'careers' && activeItemKey === career._key"
            :disabled="saving"
            :show-feedback="false"
          >
            <NGrid :cols="2" :x-gap="12">
              <NGridItem>
                <NFormItem :label="$t('page.resume.company')" required>
                  <NInput v-model:value="career.company" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.position')" required>
                  <NInput v-model:value="career.position" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.startDate')" required>
                  <NDatePicker
                    :value="careerStart(career).value"
                    type="date"
                    clearable
                    class="w-full"
                    @update:value="careerStart(career).value = $event"
                  />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.endDate')">
                  <NDatePicker
                    :value="careerEnd(career).value"
                    type="date"
                    clearable
                    class="w-full"
                    @update:value="careerEnd(career).value = $event"
                  />
                </NFormItem>
              </NGridItem>
            </NGrid>
            <NFormItem :label="$t('page.resume.jobDetails')">
              <NInput v-model:value="career.details" type="textarea" :autosize="{ minRows: 3 }" />
            </NFormItem>
          </NForm>
          <div v-else>
            <div class="text-sm text-slate-600 space-y-2">
              <div>{{ career.position }}</div>
              <div>{{ formatRange(career.startDate, career.endDate) }}</div>
              <div v-if="career.details" class="whitespace-pre-wrap" v-html="DOMPurify.sanitize(career.details)" />
            </div>
          </div>
        </article>
        <NButton :disabled="saving" dashed block @click="emit('add', 'careers')">
          + {{ $t('page.resume.addCareer') }}
        </NButton>
      </section>

      <section data-section="projects" class="mb-8 last:mb-0">
        <h3 class="mb-4 border-b border-slate-200 pb-3">
          <span class="border-l-4 border-primary pl-3 text-base font-semibold">{{ $t('page.resume.projects') }}</span>
        </h3>
        <NEmpty
          v-if="!draft.projects.length"
          size="small"
          :description="$t('page.resumeImport.noSection')"
          class="py-4"
        />
        <article
          v-for="(project, index) in draft.projects"
          :key="project._key"
          :data-item-key="project._key"
          class="mb-4 border border-slate-100 rounded-lg p-4"
        >
          <header class="mb-4 flex items-start justify-between gap-3">
            <h4 class="min-w-0 break-words text-slate-800 font-medium">
              {{ project.name || `${$t('page.resume.projects')} ${index + 1}` }}
            </h4>
            <div class="flex shrink-0 gap-4" data-item-actions>
              <template v-if="activeSection === 'projects' && activeItemKey === project._key">
                <NButton size="small" text :disabled="saving" @click="emit('cancel')">
                  {{ $t('page.resumeImport.cancelEdit') }}
                </NButton>
                <NButton size="small" text type="primary" :loading="saving" @click="emit('save', 'projects')">
                  {{ $t('page.resumeImport.save') }}
                </NButton>
              </template>
              <template v-else>
                <NPopconfirm
                  :disabled="saving || activeSection !== null"
                  @positive-click="emit('remove', 'projects', project._key)"
                >
                  <template #trigger>
                    <NButton size="small" text :disabled="saving || activeSection !== null">
                      {{ $t('page.resume.delete') }}
                    </NButton>
                  </template>
                  {{ $t('page.resume.confirmDeleteProj') }}
                </NPopconfirm>
                <NButton
                  size="small"
                  text
                  type="primary"
                  :disabled="saving"
                  @click="emit('edit', 'projects', project._key)"
                >
                  {{ $t('page.resumeImport.edit') }}
                </NButton>
              </template>
            </div>
          </header>
          <NForm
            v-if="activeSection === 'projects' && activeItemKey === project._key"
            :disabled="saving"
            :show-feedback="false"
          >
            <NGrid :cols="2" :x-gap="12">
              <NGridItem>
                <NFormItem :label="$t('page.resume.projectName')" required>
                  <NInput v-model:value="project.name" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.role')" required>
                  <NInput v-model:value="project.role" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.startDate')" required>
                  <NDatePicker
                    :value="projectStart(project).value"
                    type="date"
                    clearable
                    class="w-full"
                    @update:value="projectStart(project).value = $event"
                  />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.endDate')">
                  <NDatePicker
                    :value="projectEnd(project).value"
                    type="date"
                    clearable
                    class="w-full"
                    @update:value="projectEnd(project).value = $event"
                  />
                </NFormItem>
              </NGridItem>
            </NGrid>
            <NFormItem :label="$t('page.resume.projectDesc')" required>
              <NInput v-model:value="project.description" type="textarea" :autosize="{ minRows: 3 }" />
            </NFormItem>
            <NFormItem :label="$t('page.resume.contributionLabel')" required>
              <NInput v-model:value="project.contribution" type="textarea" :autosize="{ minRows: 2 }" />
            </NFormItem>
            <NFormItem :label="$t('page.profile.project.techStack')">
              <NDynamicTags v-model:value="project.techStack" />
            </NFormItem>
            <NFormItem :label="$t('page.profile.project.highlights')">
              <NDynamicTags v-model:value="project.highlights" />
            </NFormItem>
          </NForm>
          <div v-else>
            <div class="text-sm text-slate-600 space-y-2">
              <div>{{ project.role }} · {{ formatRange(project.startDate, project.endDate) }}</div>
              <p>{{ project.description }}</p>
              <p>{{ project.contribution }}</p>
              <div v-if="project.techStack?.length" class="flex flex-wrap gap-1">
                <NTag v-for="tag in project.techStack" :key="tag" size="small">{{ tag }}</NTag>
              </div>
              <ul v-if="project.highlights?.length" class="list-disc pl-4">
                <li v-for="(highlight, highlightIndex) in project.highlights" :key="highlightIndex">{{ highlight }}</li>
              </ul>
              <div v-if="project.url" class="break-all">{{ project.url }}</div>
            </div>
          </div>
        </article>
        <NButton :disabled="saving" dashed block @click="emit('add', 'projects')">
          + {{ $t('page.resume.addProject') }}
        </NButton>
      </section>

      <section data-section="awards" class="mb-8 last:mb-0">
        <h3 class="mb-4 border-b border-slate-200 pb-3">
          <span class="border-l-4 border-primary pl-3 text-base font-semibold">{{ $t('page.resume.awards') }}</span>
        </h3>
        <NEmpty
          v-if="!draft.awards.length"
          size="small"
          :description="$t('page.resumeImport.noSection')"
          class="py-4"
        />
        <article
          v-for="(award, index) in draft.awards"
          :key="award._key"
          :data-item-key="award._key"
          class="mb-4 border border-slate-100 rounded-lg p-4"
        >
          <header class="mb-4 flex items-start justify-between gap-3">
            <h4 class="min-w-0 break-words text-slate-800 font-medium">
              {{ award.name || `${$t('page.resume.awards')} ${index + 1}` }}
            </h4>
            <div class="flex shrink-0 gap-4" data-item-actions>
              <template v-if="activeSection === 'awards' && activeItemKey === award._key">
                <NButton size="small" text :disabled="saving" @click="emit('cancel')">
                  {{ $t('page.resumeImport.cancelEdit') }}
                </NButton>
                <NButton size="small" text type="primary" :loading="saving" @click="emit('save', 'awards')">
                  {{ $t('page.resumeImport.save') }}
                </NButton>
              </template>
              <template v-else>
                <NPopconfirm
                  :disabled="saving || activeSection !== null"
                  @positive-click="emit('remove', 'awards', award._key)"
                >
                  <template #trigger>
                    <NButton size="small" text :disabled="saving || activeSection !== null">
                      {{ $t('page.resume.delete') }}
                    </NButton>
                  </template>
                  {{ $t('page.resume.confirmDeleteAward') }}
                </NPopconfirm>
                <NButton
                  size="small"
                  text
                  type="primary"
                  :disabled="saving"
                  @click="emit('edit', 'awards', award._key)"
                >
                  {{ $t('page.resumeImport.edit') }}
                </NButton>
              </template>
            </div>
          </header>
          <NForm
            v-if="activeSection === 'awards' && activeItemKey === award._key"
            :disabled="saving"
            :show-feedback="false"
          >
            <NGrid :cols="2" :x-gap="12">
              <NGridItem>
                <NFormItem :label="$t('page.resume.awardName')" required>
                  <NInput v-model:value="award.name" />
                </NFormItem>
              </NGridItem>
              <NGridItem>
                <NFormItem :label="$t('page.resume.awardDate')" required>
                  <NDatePicker
                    :value="awardDateBind(award).value"
                    type="date"
                    clearable
                    class="w-full"
                    @update:value="awardDateBind(award).value = $event"
                  />
                </NFormItem>
              </NGridItem>
            </NGrid>
            <NFormItem :label="$t('page.resume.awardDescription')">
              <NInput v-model:value="award.description" type="textarea" :autosize="{ minRows: 2 }" />
            </NFormItem>
          </NForm>
          <div v-else>
            <div class="text-sm text-slate-600 space-y-2">
              <div>{{ award.awardDate?.slice(0, 7) || '—' }}</div>
              <p v-if="award.description" class="whitespace-pre-wrap">{{ award.description }}</p>
            </div>
          </div>
        </article>
        <NButton :disabled="saving" dashed block @click="emit('add', 'awards')">
          + {{ $t('page.resume.addAward') }}
        </NButton>
      </section>

      <section data-section="skills" class="mb-8 last:mb-0">
        <h3 class="mb-4 border-b border-slate-200 pb-3">
          <span class="border-l-4 border-primary pl-3 text-base font-semibold">{{ $t('page.resume.skills') }}</span>
        </h3>
        <NEmpty
          v-if="!draft.skills.length"
          size="small"
          :description="$t('page.resumeImport.noSection')"
          class="py-4"
        />
        <article
          v-for="(skill, index) in draft.skills"
          :key="skill._key"
          :data-item-key="skill._key"
          class="mb-4 border border-slate-100 rounded-lg p-4"
        >
          <header class="mb-4 flex items-start justify-between gap-3">
            <h4 class="min-w-0 break-words text-slate-800 font-medium">
              {{ skill.name || `${$t('page.resume.skills')} ${index + 1}` }}
            </h4>
            <div class="flex shrink-0 gap-4" data-item-actions>
              <template v-if="activeSection === 'skills' && activeItemKey === skill._key">
                <NButton size="small" text :disabled="saving" @click="emit('cancel')">
                  {{ $t('page.resumeImport.cancelEdit') }}
                </NButton>
                <NButton size="small" text type="primary" :loading="saving" @click="emit('save', 'skills')">
                  {{ $t('page.resumeImport.save') }}
                </NButton>
              </template>
              <template v-else>
                <NPopconfirm
                  :disabled="saving || activeSection !== null"
                  @positive-click="emit('remove', 'skills', skill._key)"
                >
                  <template #trigger>
                    <NButton size="small" text :disabled="saving || activeSection !== null">
                      {{ $t('page.resume.delete') }}
                    </NButton>
                  </template>
                  {{ $t('page.resume.delete') }}
                </NPopconfirm>
                <NButton
                  size="small"
                  text
                  type="primary"
                  :disabled="saving"
                  @click="emit('edit', 'skills', skill._key)"
                >
                  {{ $t('page.resumeImport.edit') }}
                </NButton>
              </template>
            </div>
          </header>
          <NForm
            v-if="activeSection === 'skills' && activeItemKey === skill._key"
            :disabled="saving"
            :show-feedback="false"
          >
            <NFormItem :label="$t('page.resume.skills')" required>
              <NInput
                v-model:value="skill.name"
                maxlength="255"
                :placeholder="$t('page.resumeImport.skillNamePlaceholder')"
              />
            </NFormItem>
            <NFormItem :label="$t('page.resumeImport.skillDescriptionPlaceholder')">
              <NInput v-model:value="skill.description" type="textarea" maxlength="500" :autosize="{ minRows: 2 }" />
            </NFormItem>
          </NForm>
          <div v-else>
            <p v-if="skill.description" class="whitespace-pre-wrap text-sm text-slate-600">{{ skill.description }}</p>
          </div>
        </article>
        <NButton :disabled="saving" dashed block @click="emit('add', 'skills')">
          + {{ $t('page.resumeImport.addSkill') }}
        </NButton>
      </section>
    </NCard>
  </div>
</template>
