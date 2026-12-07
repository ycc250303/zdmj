import { ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { fetchGetUserLlmConfig } from '@/service/api/user-llm-config';
import { getAuthorization } from '@/service/request/shared';
import { $t } from '@/locales';

const checking = ref(false);

/** 在 AI 操作产生请求及页面副作用前检查当前用户配置，状态仅用于本次检查。 */
export function useLlmConfigGuard() {
  const router = useRouter();
  const route = useRoute();

  function redirectToSettings() {
    window.$message?.warning($t('page.userSettings.llmRequired'));
    return router.push({
      name: 'user-settings',
      query: { llmRequired: '1', returnTo: route.fullPath }
    });
  }

  async function ensureLlmConfigured(): Promise<boolean> {
    if (checking.value) return false;
    const authorization = getAuthorization();
    checking.value = true;
    try {
      const { data, error } = await fetchGetUserLlmConfig();
      if (error || !data || authorization !== getAuthorization()) return false;
      if (data.configured) return true;
      await redirectToSettings();
      return false;
    } finally {
      checking.value = false;
    }
  }

  /** 处理预检查后配置被删除的情况，普通请求与流式请求共用同一业务错误规则。 */
  function handleLlmConfigError(error: unknown): boolean {
    if (typeof error !== 'object' || error === null || !('response' in error)) return false;
    const response = error.response as { data?: { code?: number | string } } | undefined;
    if (String(response?.data?.code) !== '2010') return false;
    redirectToSettings();
    return true;
  }

  return { ensureLlmConfigured, handleLlmConfigError, checkingLlmConfig: checking };
}
