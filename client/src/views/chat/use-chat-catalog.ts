import { computed, ref } from 'vue';
import {
  fetchCreateConversation,
  fetchGetConversationById,
  fetchGetConversations,
  fetchUpdateConversationConfig
} from '@/service/api/conversation';
import type { ConversationApi } from '@/service/api/conversation';
import { fetchGetKnowledgeDocumentList } from '@/service/api/knowledge';
import type { KnowledgeApi } from '@/service/api/knowledge';

export type DocumentRangeMode = 'all' | 'selected' | 'none';

/** 会话与文档按页读取；当前会话和检索范围独立于列表页面保存。 */
export function useChatCatalog(showError: (text: string) => void) {
  const conversations = ref<ConversationApi.Conversation[]>([]);
  const currentConversation = ref<ConversationApi.Conversation | null>(null);
  const currentConversationId = computed(() => currentConversation.value?.id ?? null);
  const conversationPage = ref(1);
  const conversationTotal = ref(0);
  const conversationLoading = ref(false);
  const knowledgeDocuments = ref<KnowledgeApi.KnowledgeDocumentDTO[]>([]);
  const knowledgePage = ref(1);
  const knowledgeTotal = ref(0);
  const knowledgeLoading = ref(false);
  const pageSize = 20;
  const documentRangeMode = ref<DocumentRangeMode>('all');
  const selectedDocumentIds = ref<number[] | null>(null);
  const knowledgeSelectionEmpty = computed(
    () => documentRangeMode.value === 'selected' && !selectedDocumentIds.value?.length
  );
  const useSystemKnowledge = ref(false);
  const configSaving = ref(false);
  let conversationRequest = 0;
  let knowledgeRequest = 0;
  let selectionRequest = 0;

  function syncConfig(preserveDraft = false) {
    const config = currentConversation.value?.config;
    useSystemKnowledge.value = config ? config.useSystemKnowledge : false;
    if (preserveDraft) return;
    selectedDocumentIds.value = !config || config.ragDocumentIds === null ? null : [...config.ragDocumentIds];
    if (selectedDocumentIds.value === null) documentRangeMode.value = 'all';
    else documentRangeMode.value = selectedDocumentIds.value.length > 0 ? 'selected' : 'none';
  }

  function acceptConversation(conversation: ConversationApi.Conversation, preserveDraft = false) {
    currentConversation.value = conversation;
    const index = conversations.value.findIndex(item => item.id === conversation.id);
    if (index >= 0) conversations.value[index] = conversation;
    syncConfig(preserveDraft);
  }

  async function loadConversations(page = conversationPage.value): Promise<boolean> {
    conversationRequest += 1;
    const request = conversationRequest;
    conversationLoading.value = true;
    try {
      const { data, error } = await fetchGetConversations({ page, limit: pageSize });
      if (request !== conversationRequest) return false;
      if (error || !data) {
        showError('会话列表加载失败');
        return false;
      }
      const lastPage = Math.max(1, data.totalPages);
      if (page > lastPage) return await loadConversations(lastPage);
      conversations.value = data.list;
      conversationPage.value = data.page;
      conversationTotal.value = data.total;
      return true;
    } finally {
      if (request === conversationRequest) conversationLoading.value = false;
    }
  }

  async function loadKnowledgeDocuments(page = knowledgePage.value) {
    knowledgeRequest += 1;
    const request = knowledgeRequest;
    knowledgeLoading.value = true;
    try {
      const { data, error } = await fetchGetKnowledgeDocumentList({ page, limit: pageSize });
      if (request !== knowledgeRequest) return;
      if (error || !data) {
        showError('知识文档加载失败');
        return;
      }
      knowledgeDocuments.value = data.list;
      knowledgePage.value = data.page;
      knowledgeTotal.value = data.total;
    } finally {
      if (request === knowledgeRequest) knowledgeLoading.value = false;
    }
  }

  async function selectConversation(id: number) {
    selectionRequest += 1;
    const request = selectionRequest;
    const { data, error } = await fetchGetConversationById(id);
    if (request !== selectionRequest) return false;
    if (error || !data) {
      showError('会话详情加载失败');
      return false;
    }
    acceptConversation(data);
    return true;
  }

  async function refreshCurrentConversation() {
    const id = currentConversationId.value;
    const selection = selectionRequest;
    if (id === null) return;
    const { data, error } = await fetchGetConversationById(id);
    if (selection !== selectionRequest || currentConversationId.value !== id) return;
    if (error || !data) {
      showError('会话详情加载失败');
      return;
    }
    acceptConversation(data);
  }

  function buildConversationConfig(ids = selectedDocumentIds.value): ConversationApi.ConversationConfig {
    return {
      ragDocumentIds: ids === null ? null : [...ids],
      useSystemKnowledge: useSystemKnowledge.value
    };
  }

  async function createConversation() {
    if (knowledgeSelectionEmpty.value) {
      showError('请至少选择一份可用文档');
      return null;
    }
    selectionRequest += 1;
    const selection = selectionRequest;
    const { data, error } = await fetchCreateConversation(buildConversationConfig());
    if (error || !data) {
      showError('创建会话失败');
      return null;
    }
    if (selection !== selectionRequest) return null;
    acceptConversation(data);
    await loadConversations(1);
    return data;
  }

  function clearCurrentConversation() {
    selectionRequest += 1;
    currentConversation.value = null;
    syncConfig();
  }

  async function persistConfig(preserveDocumentRange = false) {
    const saved = currentConversation.value;
    if (!saved) return true;
    const { id, configVersion } = saved;
    const selection = selectionRequest;
    const preserveDraft = knowledgeSelectionEmpty.value;
    configSaving.value = true;
    try {
      const config = buildConversationConfig(
        preserveDocumentRange ? saved.config.ragDocumentIds : selectedDocumentIds.value
      );
      const { data, error } = await fetchUpdateConversationConfig(id, config, configVersion);
      if (selection !== selectionRequest || currentConversationId.value !== id) return false;
      if (error?.response?.status === 409) {
        syncConfig();
        await refreshCurrentConversation();
        return false;
      }
      if (error || !data) {
        showError('知识库选择保存失败');
        syncConfig(preserveDraft);
        return false;
      }
      acceptConversation(data, preserveDraft);
      return true;
    } finally {
      configSaving.value = false;
    }
  }

  const configFrozen = computed(() => (currentConversation.value?.messageCount ?? 0) > 0);

  async function changeDocumentRange(mode: DocumentRangeMode) {
    if (configSaving.value || configFrozen.value) return;
    documentRangeMode.value = mode;
    selectedDocumentIds.value = mode === 'all' ? null : [];
    if (mode !== 'selected') await persistConfig();
  }

  async function toggleDocument(documentId: number, enabled: boolean) {
    if (configSaving.value || configFrozen.value || documentRangeMode.value !== 'selected') return;
    const ids = selectedDocumentIds.value ?? [];
    if (enabled) selectedDocumentIds.value = ids.includes(documentId) ? ids : [...ids, documentId];
    else selectedDocumentIds.value = ids.filter(id => id !== documentId);
    await persistConfig();
  }

  async function toggleSystemKnowledge(enabled: boolean) {
    if (configSaving.value || configFrozen.value) return;
    useSystemKnowledge.value = enabled;
    // 指定文档尚未选完时，切换系统知识库沿用已保存的个人文档范围。
    await persistConfig(knowledgeSelectionEmpty.value);
  }

  function isDocumentEnabled(id: number) {
    return selectedDocumentIds.value === null || selectedDocumentIds.value.includes(id);
  }

  return {
    conversations,
    currentConversation,
    currentConversationId,
    conversationPage,
    conversationTotal,
    conversationLoading,
    knowledgeDocuments,
    knowledgePage,
    knowledgeTotal,
    knowledgeLoading,
    pageSize,
    documentRangeMode,
    knowledgeSelectionEmpty,
    useSystemKnowledge,
    configSaving,
    loadConversations,
    loadKnowledgeDocuments,
    selectConversation,
    refreshCurrentConversation,
    createConversation,
    clearCurrentConversation,
    changeDocumentRange,
    toggleDocument,
    toggleSystemKnowledge,
    isDocumentEnabled
  };
}
