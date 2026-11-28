import type { ResumeApi } from '@/service/api/resume';

export type DraftEducation = Omit<ResumeApi.EducationDTO, 'id'> & {
  id?: number;
  _key: string;
};

export type DraftCareer = Omit<ResumeApi.CareerDTO, 'id'> & {
  id?: number;
  _key: string;
};

export type DraftProject = Omit<ResumeApi.ProjectDTO, 'id'> & {
  id?: number;
  _key: string;
};

export type DraftAward = Omit<ResumeApi.AwardDTO, 'id'> & {
  id?: number;
  _key: string;
};

export type DraftSkill = Omit<ResumeApi.SkillDTO, 'id'> & {
  id?: number;
  _key: string;
};

export interface ResumeContentDraft {
  personalInfo: ResumeApi.ResumePersonalInfo;
  skills: DraftSkill[];
  educations: DraftEducation[];
  careers: DraftCareer[];
  projects: DraftProject[];
  awards: DraftAward[];
}

function defaultPersonalInfo(source?: ResumeApi.ResumePersonalInfo): ResumeApi.ResumePersonalInfo {
  return {
    name: source?.name ?? '',
    phone: source?.phone ?? '',
    homepageUrl: source?.homepageUrl ?? '',
    preferredWorkCity: source?.preferredWorkCity ?? ''
  };
}

function newKey(prefix: string) {
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
}

function normalizeImportAwardItem(raw: ResumeApi.ResumeImportAwardItem) {
  const name = trimOrEmpty(raw.name);
  const awardDate = trimOrEmpty(raw.awardDate);
  if (!name || !awardDate) {
    return null;
  }
  return {
    name,
    awardDate,
    description: trimOrEmpty(raw.description) || undefined
  };
}

function collectImported<T, R>(items: T[] | undefined, mapItem: (item: T) => R | null) {
  return (items ?? []).flatMap(item => {
    const mapped = mapItem(item);
    return mapped ? [mapped] : [];
  });
}

/** 用 PDF 识别结果构建全量覆盖草稿（不含旧经历 id，保存时会删除未提交项） */
export function buildDraftFromImportResult(
  base: ResumeApi.ResumeContentDTO,
  parsed: ResumeApi.ResumeImportParseResult
): ResumeContentDraft {
  const educations = collectImported(parsed.educations, edu => {
    if (!edu.school || !edu.startDate) {
      return null;
    }
    return {
      _key: newKey('import-edu'),
      school: edu.school,
      major: edu.major || '',
      degree: edu.degree ?? 6,
      startDate: edu.startDate,
      endDate: edu.endDate,
      visible: edu.visible ?? true,
      gpa: edu.gpa
    };
  });

  const careers = collectImported(parsed.careers, career => {
    if (!career.company || !career.position || !career.startDate) {
      return null;
    }
    return {
      _key: newKey('import-career'),
      company: career.company,
      position: career.position,
      startDate: career.startDate,
      endDate: career.endDate,
      visible: career.visible ?? true,
      details: career.details
    };
  });

  const projects = collectImported(parsed.projects, project => {
    if (!project.name || !project.role || !project.startDate) {
      return null;
    }
    return {
      _key: newKey('import-project'),
      name: project.name,
      role: project.role,
      startDate: project.startDate,
      endDate: project.endDate,
      description: project.description || '',
      contribution: project.contribution || '',
      techStack: project.techStack ?? [],
      highlights: project.highlights ?? [],
      url: project.url,
      visible: project.visible ?? true
    };
  });

  const awards = collectImported(parsed.awards, award => {
    const normalized = normalizeImportAwardItem(award);
    if (!normalized) {
      return null;
    }
    return {
      _key: newKey('import-award'),
      name: normalized.name,
      awardDate: normalized.awardDate,
      description: normalized.description
    };
  });

  const skills: DraftSkill[] = (parsed.skills ?? []).flatMap(skill => {
    const name = trimOrEmpty(skill.name);
    if (!name) {
      return [];
    }
    return [
      {
        _key: newKey('import-skill'),
        name,
        description: trimOrEmpty(skill.description)
      }
    ];
  });

  const draft: ResumeContentDraft = {
    personalInfo: defaultPersonalInfo({
      name: parsed.personalInfo?.name ?? base.personalInfo?.name,
      phone: parsed.personalInfo?.phone ?? base.personalInfo?.phone,
      homepageUrl: parsed.personalInfo?.homepageUrl ?? base.personalInfo?.homepageUrl,
      preferredWorkCity: parsed.personalInfo?.preferredWorkCity ?? base.personalInfo?.preferredWorkCity
    }),
    skills,
    educations,
    careers,
    projects,
    awards
  };

  return draft;
}

function previewId(id: number | undefined, index: number) {
  return id ?? -(index + 1);
}

/** 把编辑草稿转成模板预览使用的简历内容。未保存条目使用负数编号，避免列表键重复。 */
export function draftToPreview(draft: ResumeContentDraft): ResumeApi.ResumeContentDTO {
  return {
    personalInfo: { ...draft.personalInfo },
    skills: draft.skills.map((item, index) => ({
      id: previewId(item.id, index),
      name: item.name,
      description: item.description
    })),
    educations: draft.educations.map((item, index) => ({
      id: previewId(item.id, index),
      school: item.school,
      major: item.major,
      degree: item.degree,
      startDate: item.startDate,
      endDate: item.endDate,
      visible: item.visible,
      gpa: item.gpa
    })),
    careers: draft.careers.map((item, index) => ({
      id: previewId(item.id, index),
      company: item.company,
      position: item.position,
      startDate: item.startDate,
      endDate: item.endDate,
      visible: item.visible,
      details: item.details
    })),
    projects: draft.projects.map((item, index) => ({
      id: previewId(item.id, index),
      name: item.name,
      startDate: item.startDate,
      endDate: item.endDate,
      role: item.role,
      description: item.description,
      contribution: item.contribution,
      techStack: item.techStack,
      highlights: item.highlights,
      url: item.url,
      visible: item.visible
    })),
    awards: draft.awards.map((item, index) => ({
      id: previewId(item.id, index),
      name: item.name,
      awardDate: item.awardDate,
      description: item.description
    }))
  };
}

export function cloneResumeForEdit(source: ResumeApi.ResumeContentDTO): ResumeContentDraft {
  return {
    personalInfo: defaultPersonalInfo(source.personalInfo),
    skills: (source.skills ?? []).map(skill => ({
      id: skill.id,
      name: skill.name,
      description: skill.description ?? '',
      _key: String(skill.id)
    })),
    educations: (source.educations ?? []).map(edu => ({
      ...edu,
      _key: String(edu.id)
    })),
    careers: (source.careers ?? []).map(career => ({
      ...career,
      _key: String(career.id)
    })),
    projects: (source.projects ?? []).map(project => ({
      ...project,
      techStack: [...(project.techStack ?? [])],
      highlights: [...(project.highlights ?? [])],
      _key: String(project.id)
    })),
    awards: (source.awards ?? []).map(award => ({
      ...award,
      _key: String(award.id)
    }))
  };
}

export function createEmptyEducation(): DraftEducation {
  return {
    _key: newKey('edu'),
    school: '',
    major: '',
    degree: 3,
    startDate: '',
    endDate: '',
    visible: true,
    gpa: ''
  };
}

export function createEmptyCareer(): DraftCareer {
  return {
    _key: newKey('career'),
    company: '',
    position: '',
    startDate: '',
    endDate: '',
    visible: true,
    details: ''
  };
}

export function createEmptyProject(): DraftProject {
  return {
    _key: newKey('project'),
    name: '',
    role: '',
    startDate: '',
    endDate: '',
    description: '',
    contribution: '',
    techStack: [],
    highlights: [],
    visible: true,
    url: ''
  };
}

export function createEmptyAward(): DraftAward {
  return {
    _key: newKey('award'),
    name: '',
    awardDate: '',
    description: ''
  };
}

function trimOrEmpty(value: string | undefined | null): string {
  return value?.trim() ?? '';
}

function stripEmptyOptionalDates<T extends { startDate?: string; endDate?: string }>(item: T): T {
  let next = { ...item } as T;
  if (!trimOrEmpty(next.endDate)) {
    const { endDate: _end, ...rest } = next;
    next = rest as T;
  }
  if (!trimOrEmpty(next.startDate)) {
    const { startDate: _start, ...rest } = next;
    next = rest as T;
  }
  return next;
}

function isBlankDraftSkill(skill: DraftSkill): boolean {
  return !skill.id && !trimOrEmpty(skill.name) && !trimOrEmpty(skill.description);
}

function isCompleteSkill(skill: DraftSkill): boolean {
  return Boolean(trimOrEmpty(skill.name));
}

function mapSkill(skill: DraftSkill): ResumeApi.SkillCreate | ResumeApi.SkillUpdate {
  if (!isCompleteSkill(skill)) {
    throw new Error('skillIncomplete');
  }
  return {
    ...(skill.id ? { id: skill.id } : {}),
    name: trimOrEmpty(skill.name),
    ...(trimOrEmpty(skill.description) ? { description: trimOrEmpty(skill.description) } : {})
  };
}

function isBlankDraftEducation(edu: DraftEducation): boolean {
  return (
    !edu.id &&
    !trimOrEmpty(edu.school) &&
    !trimOrEmpty(edu.major) &&
    !trimOrEmpty(edu.startDate) &&
    !trimOrEmpty(edu.endDate) &&
    !trimOrEmpty(edu.gpa)
  );
}

function isCompleteEducation(edu: DraftEducation): boolean {
  return Boolean(trimOrEmpty(edu.school) && trimOrEmpty(edu.major) && edu.degree && trimOrEmpty(edu.startDate));
}

function isBlankDraftCareer(career: DraftCareer): boolean {
  return (
    !career.id &&
    !trimOrEmpty(career.company) &&
    !trimOrEmpty(career.position) &&
    !trimOrEmpty(career.startDate) &&
    !trimOrEmpty(career.endDate) &&
    !trimOrEmpty(career.details)
  );
}

function isCompleteCareer(career: DraftCareer): boolean {
  return Boolean(trimOrEmpty(career.company) && trimOrEmpty(career.position) && trimOrEmpty(career.startDate));
}

function isBlankDraftProject(project: DraftProject): boolean {
  return (
    !project.id &&
    !trimOrEmpty(project.name) &&
    !trimOrEmpty(project.role) &&
    !trimOrEmpty(project.startDate) &&
    !trimOrEmpty(project.endDate) &&
    !trimOrEmpty(project.description) &&
    !trimOrEmpty(project.contribution) &&
    !trimOrEmpty(project.url) &&
    !project.techStack?.length &&
    !project.highlights?.length
  );
}

function isCompleteProject(project: DraftProject): boolean {
  return Boolean(
    trimOrEmpty(project.name) &&
      trimOrEmpty(project.role) &&
      trimOrEmpty(project.startDate) &&
      trimOrEmpty(project.description) &&
      trimOrEmpty(project.contribution)
  );
}

function isBlankDraftAward(award: DraftAward): boolean {
  return !award.id && !trimOrEmpty(award.name) && !trimOrEmpty(award.awardDate) && !trimOrEmpty(award.description);
}

function isCompleteAward(award: DraftAward): boolean {
  return Boolean(trimOrEmpty(award.name) && trimOrEmpty(award.awardDate));
}

function mapEducation(edu: DraftEducation): ResumeApi.EducationCreate | ResumeApi.EducationUpdate {
  if (!isCompleteEducation(edu)) {
    throw new Error('educationIncomplete');
  }
  return stripEmptyOptionalDates({
    ...(edu.id ? { id: edu.id } : {}),
    school: trimOrEmpty(edu.school),
    major: trimOrEmpty(edu.major),
    degree: edu.degree,
    startDate: trimOrEmpty(edu.startDate),
    ...(trimOrEmpty(edu.endDate) ? { endDate: trimOrEmpty(edu.endDate) } : {}),
    ...(trimOrEmpty(edu.gpa) ? { gpa: trimOrEmpty(edu.gpa) } : {})
  });
}

function mapCareer(career: DraftCareer): ResumeApi.CareerCreate | ResumeApi.CareerUpdate {
  if (!isCompleteCareer(career)) {
    throw new Error('careerIncomplete');
  }
  return stripEmptyOptionalDates({
    ...(career.id ? { id: career.id } : {}),
    company: trimOrEmpty(career.company),
    position: trimOrEmpty(career.position),
    startDate: trimOrEmpty(career.startDate),
    ...(trimOrEmpty(career.endDate) ? { endDate: trimOrEmpty(career.endDate) } : {}),
    ...(trimOrEmpty(career.details) ? { details: trimOrEmpty(career.details) } : {})
  });
}

function mapProject(project: DraftProject): ResumeApi.ProjectCreate | ResumeApi.ProjectUpdate {
  if (!isCompleteProject(project)) {
    throw new Error('projectIncomplete');
  }
  return stripEmptyOptionalDates({
    ...(project.id ? { id: project.id } : {}),
    name: trimOrEmpty(project.name),
    role: trimOrEmpty(project.role),
    startDate: trimOrEmpty(project.startDate),
    description: trimOrEmpty(project.description),
    contribution: trimOrEmpty(project.contribution),
    ...(trimOrEmpty(project.endDate) ? { endDate: trimOrEmpty(project.endDate) } : {}),
    ...(project.techStack?.length ? { techStack: project.techStack } : {}),
    ...(project.highlights?.length ? { highlights: project.highlights } : {}),
    ...(trimOrEmpty(project.url) ? { url: trimOrEmpty(project.url) } : {})
  });
}

function mapAward(award: DraftAward): ResumeApi.AwardCreate | ResumeApi.AwardUpdate {
  if (!isCompleteAward(award)) {
    throw new Error('awardIncomplete');
  }
  return {
    ...(award.id ? { id: award.id } : {}),
    name: trimOrEmpty(award.name),
    awardDate: trimOrEmpty(award.awardDate),
    ...(trimOrEmpty(award.description) ? { description: trimOrEmpty(award.description) } : {})
  };
}

export function createEmptySkill(): DraftSkill {
  return {
    _key: newKey('skill'),
    name: '',
    description: ''
  };
}

export function buildSaveRequest(draft: ResumeContentDraft): ResumeApi.ResumeContentSaveRequest {
  return {
    personalInfo: buildSectionRequest(draft, 'personalInfo'),
    skills: buildSectionRequest(draft, 'skills').items,
    educations: buildSectionRequest(draft, 'educations').items,
    careers: buildSectionRequest(draft, 'careers').items,
    projects: buildSectionRequest(draft, 'projects').items,
    awards: buildSectionRequest(draft, 'awards').items
  };
}

/** 只组装目标栏目，其他栏目的未完成编辑不参与校验与提交。 */
export function buildSectionRequest<K extends ResumeApi.ResumeSection>(
  draft: ResumeContentDraft,
  section: K,
  requiredItemKey?: string
): ResumeApi.ResumeSectionPayloads[K] {
  const isRequired = ({ _key: key }: { _key: string }) => key === requiredItemKey;
  const builders = {
    personalInfo: () => ({
      name: trimOrEmpty(draft.personalInfo.name),
      phone: trimOrEmpty(draft.personalInfo.phone),
      homepageUrl: trimOrEmpty(draft.personalInfo.homepageUrl),
      preferredWorkCity: trimOrEmpty(draft.personalInfo.preferredWorkCity)
    }),
    skills: () => ({
      items: draft.skills.filter(item => isRequired(item) || !isBlankDraftSkill(item)).map(mapSkill)
    }),
    educations: () => ({
      items: draft.educations.filter(item => isRequired(item) || !isBlankDraftEducation(item)).map(mapEducation)
    }),
    careers: () => ({
      items: draft.careers.filter(item => isRequired(item) || !isBlankDraftCareer(item)).map(mapCareer)
    }),
    projects: () => ({
      items: draft.projects.filter(item => isRequired(item) || !isBlankDraftProject(item)).map(mapProject)
    }),
    awards: () => ({
      items: draft.awards.filter(item => isRequired(item) || !isBlankDraftAward(item)).map(mapAward)
    })
  };
  return builders[section]() as ResumeApi.ResumeSectionPayloads[K];
}
