import { h } from 'vue';
import { NButton } from 'naive-ui';
import { $t } from '@/locales';

export function setupAppVersionNotification() {
  const UPDATE_CHECK_INTERVAL = 3 * 60 * 1000;
  const UPDATE_CHECK_TIMEOUT = 30 * 1000;

  const canAutoUpdateApp = import.meta.env.VITE_AUTOMATICALLY_DETECT_UPDATE === 'Y' && import.meta.env.PROD;
  if (!canAutoUpdateApp) return;

  let isShow = false;
  let updateInterval: ReturnType<typeof setInterval> | undefined;
  let pendingCheck: AbortController | undefined;

  const checkForUpdates = async () => {
    if (isShow || pendingCheck || document.visibilityState !== 'visible') return;

    const check = new AbortController();
    pendingCheck = check;
    // 后台切换、网络超时都不应占住下一次检查，也不能释放新请求的状态。
    const timeout = window.setTimeout(() => check.abort(), UPDATE_CHECK_TIMEOUT);
    let buildTime;
    try {
      buildTime = await getHtmlBuildTime(check.signal);
    } catch {
      return;
    } finally {
      window.clearTimeout(timeout);
      if (pendingCheck === check) pendingCheck = undefined;
    }

    if (check.signal.aborted || !buildTime || buildTime === BUILD_TIME || !window.$notification) {
      return;
    }

    isShow = true;

    const n = window.$notification.create({
      title: $t('system.updateTitle'),
      content: $t('system.updateContent'),
      action() {
        return h('div', { style: { display: 'flex', justifyContent: 'end', gap: '12px', width: '325px' } }, [
          h(
            NButton,
            {
              onClick() {
                n?.destroy();
                isShow = false;
              }
            },
            () => $t('system.updateCancel')
          ),
          h(
            NButton,
            {
              type: 'primary',
              onClick() {
                location.reload();
              }
            },
            () => $t('system.updateConfirm')
          )
        ]);
      },
      onClose() {
        isShow = false;
      }
    });
  };

  document.addEventListener('visibilitychange', () => {
    clearInterval(updateInterval);
    if (document.visibilityState !== 'visible') {
      pendingCheck?.abort();
      pendingCheck = undefined;
      return;
    }

    // 恢复可见时立即检查一次，后台打开的标签页也从此时开始计时。
    checkForUpdates();
    updateInterval = setInterval(checkForUpdates, UPDATE_CHECK_INTERVAL);
  });

  if (document.visibilityState === 'visible') {
    updateInterval = setInterval(checkForUpdates, UPDATE_CHECK_INTERVAL);
  }
}

async function getHtmlBuildTime(signal: AbortSignal) {
  const baseUrl = import.meta.env.VITE_BASE_URL || '/';

  const res = await fetch(`${baseUrl}index.html?time=${Date.now()}`, { signal });
  if (!res.ok) return null;

  const html = await res.text();

  const match = html.match(/<meta name="buildTime" content="(.*)">/);

  return match?.[1];
}
