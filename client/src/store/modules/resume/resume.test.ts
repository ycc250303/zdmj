import { createApp, h, nextTick } from 'vue';
import { createPinia, setActivePinia } from 'pinia';
import * as naive from 'naive-ui';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  fetchConfirmResumeImport,
  fetchGetMyResumeContent,
  fetchParseResumeImportFile,
  fetchSaveResumeSection
} from '@/service/api/resume';
import type { ResumeApi } from '@/service/api/resume';
import ResumeEditPanel from '@/views/resume-import/components/ResumeEditPanel.vue';
import ResumeImportPage from '@/views/resume-import/index.vue';
import { useResumeStore } from './index';

vi.mock('@/locales', () => ({ $t: (key: string) => key }));
vi.mock('@/service/api/resume', () => ({
  fetchConfirmResumeImport: vi.fn(),
  fetchGetMyResumeContent: vi.fn(),
  fetchParseResumeImportFile: vi.fn(),
  fetchSaveResumeSection: vi.fn()
}));

const initial: ResumeApi.ResumeContentDTO = {
  skills: [{ id: 1, name: 'Java' }],
  educations: [{ id: 2, school: '大学', major: '计算机', degree: 3, startDate: '2020-09-01', visible: true }],
  careers: [],
  projects: [],
  awards: [],
  personalInfo: { name: '原姓名' }
};
const unmounts: (() => void)[] = [];

beforeEach(() => {
  vi.resetAllMocks();
  vi.stubGlobal('$message', { warning: vi.fn(), success: vi.fn(), error: vi.fn() });
  setActivePinia(createPinia());
  vi.mocked(fetchGetMyResumeContent).mockResolvedValue({ data: structuredClone(initial), error: null } as never);
});
afterEach(() => {
  unmounts.splice(0).forEach(unmount => unmount());
  vi.unstubAllGlobals();
});

async function loaded() {
  const store = useResumeStore();
  await store.load();
  return store;
}

async function mountPanel() {
  const store = await loaded();
  const container = document.createElement('div');
  document.body.append(container);
  const app = createApp({
    render: () =>
      h(ResumeEditPanel, {
        draft: store.draft!,
        activeSection: store.activeSection,
        activeItemKey: store.activeItemKey,
        saving: store.isSaving,
        'onUpdate:draft': value => {
          store.draft = value;
        },
        onEdit: store.beginEdit,
        onAdd: store.addItem,
        onRemove: store.removeItem,
        onSave: store.saveSection,
        onCancel: store.cancelSection
      })
  });
  Object.entries(naive)
    .filter(([name]) => /^N[A-Z]/.test(name))
    .forEach(([name, component]) => app.component(name, component as Parameters<typeof app.component>[1]));
  app.mount(container);
  unmounts.push(() => {
    app.unmount();
    container.remove();
  });
  await nextTick();
  return { store, container };
}

function buttons(container: HTMLElement, label: string) {
  return Array.from(container.querySelectorAll('button')).filter(button => button.textContent?.trim() === label);
}

describe('简历栏目编辑与导入确认', () => {
  it('已有项目包含数组字段时，各栏目编辑和添加均可打开，取消保留原项目内容', async () => {
    const project: ResumeApi.ProjectDTO = {
      id: 3,
      name: '测试项目',
      role: '开发',
      startDate: '2024-01-01',
      description: '项目描述',
      contribution: '个人贡献',
      techStack: ['Java'],
      highlights: ['完成接口'],
      visible: true
    };
    vi.mocked(fetchGetMyResumeContent).mockResolvedValueOnce({
      data: { ...structuredClone(initial), projects: [project] },
      error: null
    } as never);
    const { store, container } = await mountPanel();
    expect(() => store.beginEdit('educations', '2')).not.toThrow();
    await nextTick();
    expect(container.querySelector('[data-section="educations"] .n-form')).not.toBeNull();
    store.cancelSection();
    expect(() => store.addItem('projects')).not.toThrow();
    await nextTick();
    expect(store.draft!.projects).toHaveLength(2);
    expect(container.querySelector('[data-section="projects"] .n-form')).not.toBeNull();
    store.draft!.projects[0].techStack!.push('SQL');
    store.draft!.projects[0].highlights!.push('尚未保存的修改');
    expect(store.resume!.projects[0].techStack).toEqual(['Java']);
    expect(store.resume!.projects[0].highlights).toEqual(['完成接口']);
    store.cancelSection();
    expect(store.draft!.projects).toHaveLength(1);
    expect(store.draft!.projects[0].techStack).toEqual(['Java']);
    expect(store.draft!.projects[0].highlights).toEqual(['完成接口']);
  });

  it('保存教育经历仅提交目标栏目，保存失败保留编辑内容', async () => {
    const store = await loaded();
    store.beginEdit('educations');
    store.draft!.educations[0].school = '新大学';
    vi.mocked(fetchSaveResumeSection).mockResolvedValue({ data: null, error: new Error('失败') } as never);
    expect(await store.saveSection('educations')).toBe(false);
    expect(store.draft!.educations[0].school).toBe('新大学');
    expect(store.resume!.educations[0].school).toBe('大学');
    expect(store.activeSection).toBe('educations');
    expect(fetchSaveResumeSection).toHaveBeenCalledWith('educations', {
      items: [{ id: 2, school: '新大学', major: '计算机', degree: 3, startDate: '2020-09-01' }]
    });
    expect(fetchConfirmResumeImport).not.toHaveBeenCalled();
    store.cancelEdit();
    expect(store.draft!.educations[0].school).toBe('大学');
  });

  it('保存期间阻止重复提交和取消，成功后接收新编号', async () => {
    const store = await loaded();
    store.beginEdit('skills');
    store.draft!.skills.push({ _key: 'new', name: 'SQL' });
    let complete!: (value: never) => void;
    vi.mocked(fetchSaveResumeSection).mockReturnValue(
      new Promise(resolve => {
        complete = resolve;
      })
    );
    const pending = store.saveSection('skills');
    expect(store.isSaving).toBe(true);
    expect(await store.saveSection('skills')).toBe(false);
    store.cancelEdit();
    expect(store.activeSection).toBe('skills');
    complete({ data: { ...initial, skills: [...initial.skills, { id: 20, name: 'SQL' }] }, error: null } as never);
    expect(await pending).toBe(true);
    expect(fetchSaveResumeSection).toHaveBeenCalledTimes(1);
    expect(store.draft!.skills[1].id).toBe(20);
    expect(store.activeSection).toBeNull();
  });

  it('解析结果先预览，取消不写入，确认后整体保存', async () => {
    const store = await loaded();
    store.previewParsed({ skills: [{ name: 'Python' }], warnings: ['请检查教育经历'] });
    expect(store.isImportPreview).toBe(true);
    expect(store.resume!.skills[0].name).toBe('Java');
    expect(fetchConfirmResumeImport).not.toHaveBeenCalled();
    expect(store.importWarnings).toEqual(['请检查教育经历']);
    store.cancelEdit();
    expect(store.draft!.skills[0].name).toBe('Java');
    store.previewParsed({ skills: [{ name: 'Python' }] });
    vi.mocked(fetchConfirmResumeImport).mockResolvedValue({
      data: { ...initial, skills: [{ id: 30, name: 'Python' }], educations: [] },
      error: null
    } as never);
    expect(await store.confirmImport()).toBe(true);
    expect(fetchConfirmResumeImport).toHaveBeenCalledWith(
      expect.objectContaining({ skills: [{ name: 'Python' }], educations: [], careers: [], projects: [], awards: [] })
    );
    expect(fetchSaveResumeSection).not.toHaveBeenCalled();
    expect(store.isImportPreview).toBe(false);
    expect(store.resume!.skills[0].id).toBe(30);
  });

  it('导入保存失败保留预览，用户能够修正后重新确认', async () => {
    const store = await loaded();
    store.previewParsed({ skills: [{ name: 'Python' }] });
    vi.mocked(fetchConfirmResumeImport).mockResolvedValue({ data: null, error: new Error('失败') } as never);
    expect(await store.confirmImport()).toBe(false);
    expect(store.isImportPreview).toBe(true);
    expect(store.draft!.skills[0].name).toBe('Python');
    expect(store.resume!.skills[0].name).toBe('Java');
  });

  it('真实上传控件解析PDF后显示确认入口，确认之前保留原简历', async () => {
    const container = document.createElement('div');
    document.body.append(container);
    const app = createApp(ResumeImportPage);
    Object.entries(naive)
      .filter(([name]) => /^N[A-Z]/.test(name))
      .forEach(([name, component]) => app.component(name, component as Parameters<typeof app.component>[1]));
    app.mount(container);
    unmounts.push(() => {
      app.unmount();
      container.remove();
    });
    const store = useResumeStore();
    await vi.waitFor(() => expect(container.querySelector('input[type="file"]')).not.toBeNull());
    vi.mocked(fetchParseResumeImportFile).mockResolvedValue({
      data: { skills: [{ name: 'Python' }] },
      error: null
    } as never);
    const file = new File(['%PDF-1.4\n'], 'resume.pdf', { type: 'application/pdf' });
    const transfer = new DataTransfer();
    transfer.items.add(file);
    const input = container.querySelector<HTMLInputElement>('input[type="file"]')!;
    input.files = transfer.files;
    input.dispatchEvent(new Event('change', { bubbles: true }));
    await vi.waitFor(() => expect(store.isImportPreview).toBe(true));
    expect(fetchParseResumeImportFile).toHaveBeenCalledWith(file);
    expect(fetchConfirmResumeImport).not.toHaveBeenCalled();
    expect(store.resume!.skills[0].name).toBe('Java');
    vi.mocked(fetchConfirmResumeImport).mockResolvedValue({
      data: { ...initial, skills: [{ id: 40, name: 'Python' }] },
      error: null
    } as never);
    buttons(container, 'page.resumeImport.applyToResume')[0].click();
    await vi.waitFor(() => expect(store.resume!.skills[0].name).toBe('Python'));
    expect(fetchConfirmResumeImport).toHaveBeenCalledTimes(1);
  });

  it('正文条目右上角提供编辑与删除，原地保存只提交对应栏目', async () => {
    const { store, container } = await mountPanel();
    const education = container.querySelector<HTMLElement>('[data-section="educations"]')!;
    const article = education.querySelector('article')!;
    const actions = article.querySelector<HTMLElement>('[data-item-actions]')!;
    expect(buttons(actions, 'page.resumeImport.edit')).toHaveLength(1);
    expect(buttons(actions, 'page.resume.delete')).toHaveLength(1);
    expect(actions.parentElement).toBe(article.querySelector('header'));
    expect(container.textContent).not.toContain('page.resume.saveSync');
    buttons(actions, 'page.resumeImport.edit')[0].click();
    await nextTick();
    expect(store.activeSection).toBe('educations');
    const input = Array.from(container.querySelectorAll('input')).find(element => element.value === '大学')!;
    expect(input).toBeDefined();
    input.value = '编辑大学';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    expect(store.draft!.educations[0].school).toBe('编辑大学');
    vi.mocked(fetchSaveResumeSection).mockResolvedValue({
      data: { ...initial, educations: [{ ...initial.educations[0], school: '编辑大学' }] },
      error: null
    } as never);
    buttons(education, 'page.resumeImport.save')[0].click();
    await vi.waitFor(() => expect(store.activeSection).toBeNull());
    expect(store.resume!.educations[0].school).toBe('编辑大学');
    expect(fetchSaveResumeSection).toHaveBeenCalledTimes(1);
  });

  it.each(['educations', 'careers', 'projects', 'awards', 'skills'] as const)(
    '添加%s后原地展示表单，重复添加和跨栏目编辑均提示先保存',
    async section => {
      const { store, container } = await mountPanel();
      const block = container.querySelector<HTMLElement>(`[data-section="${section}"]`)!;
      const previous = store.draft![section].length;
      const add = Array.from(block.querySelectorAll('button')).find(button =>
        button.textContent?.trim().startsWith('+')
      )!;
      add.click();
      await nextTick();
      expect(store.draft![section]).toHaveLength(previous + 1);
      expect(store.activeSection).toBe(section);
      const article = block.querySelectorAll('article')[previous];
      expect(article.querySelector('.n-form')).not.toBeNull();
      expect(buttons(article as HTMLElement, 'page.resumeImport.save')).toHaveLength(1);
      expect(buttons(article as HTMLElement, 'page.resumeImport.cancelEdit')).toHaveLength(1);
      add.click();
      await nextTick();
      expect(store.draft![section]).toHaveLength(previous + 1);
      expect(window.$message?.warning).toHaveBeenCalledWith('page.resumeImport.savePendingFirst');
      buttons(
        container.querySelector<HTMLElement>('[data-section="personalInfo"]')!,
        'page.resumeImport.edit'
      )[0].click();
      expect(store.activeSection).toBe(section);
      buttons(article as HTMLElement, 'page.resumeImport.cancelEdit')[0].click();
      await nextTick();
      expect(store.draft![section]).toHaveLength(previous);
      expect(store.activeSection).toBeNull();
      expect(fetchSaveResumeSection).not.toHaveBeenCalled();
    }
  );

  it('新条目完整填写后保存，收到数据库编号后继续允许添加；保存失败保留表单', async () => {
    const { store, container } = await mountPanel();
    const block = container.querySelector<HTMLElement>('[data-section="skills"]')!;
    const add = Array.from(block.querySelectorAll('button')).find(button =>
      button.textContent?.trim().startsWith('+')
    )!;
    add.click();
    await nextTick();
    const article = block.querySelectorAll<HTMLElement>('article')[1];
    const input = article.querySelector('input')!;
    input.value = 'SQL';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    vi.mocked(fetchSaveResumeSection).mockResolvedValue({ data: null, error: new Error('失败') } as never);
    buttons(article, 'page.resumeImport.save')[0].click();
    await vi.waitFor(() => expect(fetchSaveResumeSection).toHaveBeenCalledTimes(1));
    expect(store.activeSection).toBe('skills');
    expect(article.querySelector('input')!.value).toBe('SQL');
    await vi.waitFor(() => expect(store.isSaving).toBe(false));
    await nextTick();
    vi.mocked(fetchSaveResumeSection).mockResolvedValue({
      data: { ...initial, skills: [...initial.skills, { id: 22, name: 'SQL' }] },
      error: null
    } as never);
    buttons(article, 'page.resumeImport.save')[0].click();
    await vi.waitFor(() => expect(store.activeSection).toBeNull());
    expect(fetchSaveResumeSection).toHaveBeenLastCalledWith('skills', {
      items: [{ id: 1, name: 'Java' }, { name: 'SQL' }]
    });
    expect(store.draft!.skills[1].id).toBe(22);
    add.click();
    await nextTick();
    expect(store.draft!.skills).toHaveLength(3);
  });

  it.each(['educations', 'careers', 'projects', 'awards', 'skills'] as const)(
    '空白%s表单保存时校验必填字段且保留草稿',
    async section => {
      const store = await loaded();
      store.addItem(section);
      const key = store.activeItemKey;
      expect(await store.saveSection(section)).toBe(false);
      expect(store.activeItemKey).toBe(key);
      expect(window.$message?.warning).toHaveBeenCalled();
      expect(fetchSaveResumeSection).not.toHaveBeenCalled();
    }
  );

  it('取消修改恢复原条目，删除经确认后提交剩余列表，删除失败恢复正文', async () => {
    const { store, container } = await mountPanel();
    const block = container.querySelector<HTMLElement>('[data-section="educations"]')!;
    buttons(block, 'page.resumeImport.edit')[0].click();
    await nextTick();
    const input = Array.from(block.querySelectorAll('input')).find(item => item.value === '大学')!;
    input.value = '取消的修改';
    input.dispatchEvent(new Event('input', { bubbles: true }));
    await nextTick();
    buttons(block, 'page.resumeImport.cancelEdit')[0].click();
    await nextTick();
    expect(store.draft!.educations[0].school).toBe('大学');
    vi.mocked(fetchSaveResumeSection).mockResolvedValue({ data: { ...initial, educations: [] }, error: null } as never);
    buttons(block, 'page.resume.delete')[0].click();
    await vi.waitFor(() => expect(document.querySelector('.n-popconfirm')).not.toBeNull());
    expect(fetchSaveResumeSection).not.toHaveBeenCalled();
    document.querySelector<HTMLButtonElement>('.n-popconfirm__action button:last-child')!.click();
    await vi.waitFor(() => expect(store.draft!.educations).toHaveLength(0));
    expect(fetchSaveResumeSection).toHaveBeenCalledWith('educations', { items: [] });
    vi.mocked(fetchSaveResumeSection).mockResolvedValue({ data: null, error: new Error('删除失败') } as never);
    expect(await store.removeItem('skills', '1')).toBe(false);
    expect(store.draft!.skills[0].name).toBe('Java');
    expect(store.activeSection).toBeNull();
  });

  it('导入预览中的新增保存只修改预览，取消条目保留此前修改，确认导入前要求完成编辑', async () => {
    const store = await loaded();
    store.previewParsed({ skills: [{ name: 'Python' }] });
    store.addItem('skills');
    store.draft!.skills[1].name = 'SQL';
    expect(await store.confirmImport()).toBe(false);
    expect(fetchConfirmResumeImport).not.toHaveBeenCalled();
    expect(await store.saveSection('skills')).toBe(true);
    expect(fetchSaveResumeSection).not.toHaveBeenCalled();
    const { _key: key } = store.draft!.skills[0];
    store.beginEdit('skills', key);
    store.draft!.skills[0].name = '取消的内容';
    store.cancelSection();
    expect(store.draft!.skills.map(item => item.name)).toEqual(['Python', 'SQL']);
    store.cancelEdit();
    expect(store.draft!.skills.map(item => item.name)).toEqual(['Java']);
  });
});
