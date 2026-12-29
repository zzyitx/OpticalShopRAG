import { computed, reactive, ref } from 'vue';
import { useRoute } from 'vue-router';
import { defineStore } from 'pinia';
import { useLoading } from '@sa/hooks';
import { fetchGetUserInfo, fetchLogin, fetchLogout } from '@/service/api';
import { useRouterPush } from '@/hooks/common/router';
import { localStg } from '@/utils/storage';
import { SetupStoreId } from '@/enum';
import { $t } from '@/locales';
import { useRouteStore } from '../route';
import { useTabStore } from '../tab';
import { clearAuthStorage, getToken } from './shared';

export const useAuthStore = defineStore(SetupStoreId.Auth, () => {
  const route = useRoute();
  const routeStore = useRouteStore();
  const tabStore = useTabStore();
  const { toLogin, redirectFromLogin } = useRouterPush(false);
  const { loading: loginLoading, startLoading, endLoading } = useLoading();

  const token = ref(getToken());
  // 登录和退出划分不同会话。当前账号在同一会话内正常续签时，已发出的资料请求仍然有效。
  const sessionVersion = ref(0);
  const defaultUserInfo: Api.Auth.UserInfo = {
    id: 0,
    username: '',
    role: 'USER',
    permissions: [],
    orgTags: [],
    primaryOrg: ''
  };

  const userInfo: Api.Auth.UserInfo = reactive({ ...defaultUserInfo });

  const isAdmin = computed(() => userInfo.role === 'ADMIN');

  function hasPermission(permissionCode: string) {
    return isAdmin.value || userInfo.permissions.includes('*') || userInfo.permissions.includes(permissionCode);
  }

  /** is super role in static route */
  const isStaticSuper = computed(() => {
    const { VITE_AUTH_ROUTE_MODE, VITE_STATIC_SUPER_ROLE } = import.meta.env;

    return VITE_AUTH_ROUTE_MODE === 'static' && userInfo.role === VITE_STATIC_SUPER_ROLE;
  });

  /** Is login */
  const isLogin = computed(() => Boolean(token.value));

  /** Reset auth store */
  async function resetStore() {
    sessionVersion.value += 1;
    const session = sessionVersion.value;
    endLoading();
    recordUserId();

    clearAuthStorage();
    token.value = '';
    Object.assign(userInfo, defaultUserInfo);
    useChatStore().handleAuthReset();
    useKnowledgeBaseStore().resetUploads();

    if (!route.meta.constant) {
      await toLogin();
    }

    if (session !== sessionVersion.value) return;
    tabStore.cacheTabs();
    routeStore.resetStore();
  }

  /** Record the user ID of the previous login session Used to compare with the current user ID on next login */
  function recordUserId() {
    if (!userInfo.id) {
      return;
    }

    // Store current user ID locally for next login comparison
    localStg.set('lastLoginUserId', userInfo.id);
  }

  /**
   * Check if current login user is different from previous login user If different, clear all tabs
   *
   * @returns {boolean} Whether to clear all tabs
   */
  function checkTabClear(): boolean {
    if (!userInfo.id) {
      return false;
    }

    const lastLoginUserId = localStg.get('lastLoginUserId');

    // Clear all tabs if current user is different from previous user
    if (!lastLoginUserId || lastLoginUserId !== userInfo.id) {
      localStg.remove('globalTabs');
      tabStore.clearTabs();

      localStg.remove('lastLoginUserId');
      return true;
    }

    localStg.remove('lastLoginUserId');
    return false;
  }

  /**
   * Login
   *
   * @param userName User name
   * @param password Password
   * @param [redirect=true] Whether to redirect after login. Default is `true`
   */
  async function login(userName: string, password: string, redirect = true) {
    sessionVersion.value += 1;
    const session = sessionVersion.value;
    startLoading();
    try {
      const { data, error } = await fetchLogin(userName, password);
      if (session !== sessionVersion.value) return false;
      if (error || !data?.token) {
        await resetStore();
        return false;
      }

      // 首次资料查询使用登录返回的令牌。若此时收到续签头，后续 HTTP 和 WebSocket 都使用新令牌。
      localStg.set('token', data.token);
      localStg.set('refreshToken', data.refreshToken);
      const pass = await getUserInfo(session);
      if (session !== sessionVersion.value) return false;
      if (!pass) {
        await resetStore();
        return false;
      }
      token.value = getToken();
      const clearedTabs = checkTabClear();
      await redirectFromLogin(redirect && !clearedTabs);
      if (session !== sessionVersion.value) return false;
      window.$notification?.success({
        title: $t('page.login.common.loginSuccess'),
        content: $t('page.login.common.welcomeBack', { userName: userInfo.username }),
        duration: 4500
      });
      return true;
    } finally {
      if (session === sessionVersion.value) endLoading();
    }
  }

  async function getUserInfo(session: number) {
    const { data: info, error } = await fetchGetUserInfo();
    if (session !== sessionVersion.value || error || !info) return false;
    Object.assign(userInfo, info);
    return true;
  }

  async function initUserInfo() {
    const originalToken = getToken();
    if (!originalToken) return;
    const session = sessionVersion.value;
    const pass = await getUserInfo(session);
    // 登录已切换或同一会话的令牌已更新时，之前失败的资料请求不能再让当前用户退出。
    if (!pass && session === sessionVersion.value && originalToken === getToken()) await resetStore();
  }

  /** Set token (used for seamless token refresh) */
  function setToken(newToken: string) {
    token.value = newToken;
    localStg.set('token', newToken);
  }

  async function logout() {
    const session = sessionVersion.value;
    const { error } = await fetchLogout();
    if (!error && session === sessionVersion.value) await resetStore();
  }

  return {
    token,
    sessionVersion,
    userInfo,
    isStaticSuper,
    isLogin,
    isAdmin,
    hasPermission,
    loginLoading,
    resetStore,
    login,
    logout,
    initUserInfo,
    setToken
  };
});
