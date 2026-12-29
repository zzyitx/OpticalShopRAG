import { createLocalforage, createStorage } from '@sa/utils';

const storagePrefix = import.meta.env.VITE_STORAGE_PREFIX || '';

export const localStg = createStorage<StorageType.Local>('local', storagePrefix);

// 已登录用户可能长期不进入登录页，应用启动时即从旧记录移除密码。
function migrateRememberedLogin() {
  const saved = localStg.get('rememberedLogin');
  if (!saved) return;
  if (typeof saved.userName !== 'string' || !saved.userName.trim()) {
    localStg.remove('rememberedLogin');
  } else if ('password' in saved) {
    localStg.set('rememberedLogin', { userName: saved.userName });
  }
}

migrateRememberedLogin();

export const sessionStg = createStorage<StorageType.Session>('session', storagePrefix);

export const localforage = createLocalforage<StorageType.Local>('local');
