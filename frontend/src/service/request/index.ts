import type { AxiosResponse, InternalAxiosRequestConfig } from 'axios';
import { AxiosError } from 'axios';
import type { RequestOption } from '@sa/axios';
import { BACKEND_ERROR_CODE, createFlatRequest } from '@sa/axios';
import { useAuthStore } from '@/store/modules/auth';
import { getServiceBaseURL } from '@/utils/service';
import { $t } from '@/locales';
import { getAuthorization, handleExpiredRequest, normalizeBackendMessage, showErrorMsg } from './shared';
import type { RequestInstanceState } from './type';

const isHttpProxy = import.meta.env.DEV && import.meta.env.VITE_HTTP_PROXY === 'Y';
const { baseURL } = getServiceBaseURL(import.meta.env, isHttpProxy);
const DEFAULT_REQUEST_TIMEOUT_MS = 10000;
const backendErrorCodes = new Set<string>([
  BACKEND_ERROR_CODE,
  AxiosError.ERR_BAD_REQUEST,
  AxiosError.ERR_BAD_RESPONSE
]);

// 本地通过 SSH 连接远端依赖时允许调整等待时间，避免成功响应被客户端提前中断。
function resolveRequestTimeout() {
  const configuredTimeout = Number(import.meta.env.VITE_HTTP_TIMEOUT);
  if (Number.isFinite(configuredTimeout) && configuredTimeout > 0) {
    return configuredTimeout;
  }

  return DEFAULT_REQUEST_TIMEOUT_MS;
}

const requestTimeout = resolveRequestTimeout();

// 这些标记仅保留在 Axios 配置中，重试时沿用原始请求的登录会话，不发送给服务端。
interface SessionConfig extends InternalAxiosRequestConfig {
  sessionVersion?: number;
  retriedAfterRefresh?: boolean;
}

function isCurrentSession(config: SessionConfig) {
  return config.sessionVersion === useAuthStore().sessionVersion;
}

function usesCurrentToken(config: SessionConfig) {
  const sent = config.headers.get('Authorization');
  return Boolean(sent) && sent === getAuthorization();
}

// 同一请求最多重试一次，刷新接口不能等待它自己的续签结果。
function canRefresh(config: SessionConfig) {
  return (
    config.url !== '/auth/refreshToken' &&
    !config.retriedAfterRefresh &&
    Boolean(config.headers.get('Authorization')) &&
    Boolean(getAuthorization())
  );
}

// 业务失败与 HTTP 4xx、5xx 都优先展示接口文案。网络异常沿用客户端的具体错误。
function resolveRequestError(error: AxiosError<App.Service.Response>) {
  if (!error.code || !backendErrorCodes.has(error.code)) {
    return { message: error.message, backendErrorCode: '' };
  }
  const data = error.response?.data;
  const fallback = error.code === BACKEND_ERROR_CODE ? '请求失败，请稍后重试' : error.message;
  return { message: normalizeBackendMessage(data?.message || fallback), backendErrorCode: String(data?.code ?? '') };
}

function getFlatRequest(options: Partial<RequestOption<App.Service.Response>> = {}) {
  const request = createFlatRequest<App.Service.Response, RequestInstanceState>(
    {
      baseURL,
      timeout: requestTimeout
    },
    {
      onRequest(config: SessionConfig) {
        config.sessionVersion ??= useAuthStore().sessionVersion;
        if (!isCurrentSession(config)) throw new AxiosError('登录会话已切换', AxiosError.ERR_CANCELED, config);
        config.headers.set('Authorization', getAuthorization());
        return config;
      },
      onTokenRefresh(newToken, config) {
        // 同一旧令牌发出的并行请求也可能先后返回，较晚的旧响应不能覆盖已有续签。
        if (isCurrentSession(config) && usesCurrentToken(config)) useAuthStore().setToken(newToken);
      },
      isBackendSuccess(response) {
        // to change this logic by yourself, you can modify the `VITE_SERVICE_SUCCESS_CODE` in `.env` file
        return String(response.data.code) === import.meta.env.VITE_SERVICE_SUCCESS_CODE;
      },
      async onBackendFail(response, instance) {
        const config: SessionConfig = response.config;
        if (!isCurrentSession(config)) return null;
        const authStore = useAuthStore();
        const responseCode = String(response.data.code);

        function handleLogout() {
          if (isCurrentSession(config) && usesCurrentToken(config)) authStore.resetStore();
        }

        function logoutAndCleanup() {
          handleLogout();
          window.removeEventListener('beforeunload', handleLogout);

          request.state.errMsgStack = request.state.errMsgStack.filter(msg => msg !== response.data.message);
        }

        // when the backend response code is in `logoutCodes`, it means the user will be logged out and redirected to login page
        const logoutCodes = import.meta.env.VITE_SERVICE_LOGOUT_CODES?.split(',') || [];
        if (logoutCodes.includes(responseCode)) {
          handleLogout();
          return null;
        }

        // when the backend response code is in `modalLogoutCodes`, it means the user will be logged out by displaying a modal
        const modalLogoutCodes = import.meta.env.VITE_SERVICE_MODAL_LOGOUT_CODES?.split(',') || [];
        if (modalLogoutCodes.includes(responseCode) && !request.state.errMsgStack?.includes(response.data.message)) {
          request.state.errMsgStack = [...(request.state.errMsgStack || []), response.data.message];

          // prevent the user from refreshing the page
          window.addEventListener('beforeunload', handleLogout);

          window.$dialog?.error({
            title: $t('common.error'),
            content: response.data.message,
            positiveText: $t('common.confirm'),
            maskClosable: false,
            closeOnEsc: false,
            onPositiveClick() {
              logoutAndCleanup();
            },
            onClose() {
              logoutAndCleanup();
            }
          });

          return null;
        }

        const expiredTokenCodes = import.meta.env.VITE_SERVICE_EXPIRED_TOKEN_CODES?.split(',') || [];
        if (expiredTokenCodes.includes(responseCode) && canRefresh(config)) {
          const success =
            !usesCurrentToken(config) || (await handleExpiredRequest(request.state, authStore.sessionVersion));
          if (success && isCurrentSession(config)) {
            config.retriedAfterRefresh = true;
            return instance.request(config) as Promise<AxiosResponse>;
          }
        }

        return null;
      },
      transformBackendResponse(response) {
        return response.data.data;
      },
      onError(error) {
        if (error.code === 'ERR_CANCELED' || (error.config && !isCurrentSession(error.config))) return;

        const { message, backendErrorCode } = resolveRequestError(error);

        // 对需要登录的 403 做兜底处理；带业务文案的 403 继续向用户展示具体错误
        if (error.response?.status === 403) {
          const hasAuthorization = error.config && usesCurrentToken(error.config);
          const hasBackendMessage = Boolean(error.response.data?.message);

          if (hasAuthorization && !hasBackendMessage) {
            const authStore = useAuthStore();
            authStore.resetStore();
            return;
          }
        }

        // the error message is displayed in the modal
        const modalLogoutCodes = import.meta.env.VITE_SERVICE_MODAL_LOGOUT_CODES?.split(',') || [];
        if (modalLogoutCodes.includes(backendErrorCode)) {
          return;
        }

        // when the token is expired, refresh token and retry request, so no need to show error message
        const expiredTokenCodes = import.meta.env.VITE_SERVICE_EXPIRED_TOKEN_CODES?.split(',') || [];
        if (expiredTokenCodes.includes(backendErrorCode)) {
          return;
        }

        showErrorMsg(request.state, message);
      },
      ...options
    }
  );

  return request;
}

export const request = getFlatRequest();
