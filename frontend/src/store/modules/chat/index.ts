import { useWebSocket } from '@vueuse/core';
import { request } from '@/service/request';

export const useChatStore = defineStore(SetupStoreId.Chat, () => {
  const NON_RETRYABLE_CLOSE_CODES = new Set([1002, 1003, 1007, 1008]);
  const WS_HEARTBEAT_PING = '__chat_ping__';
  const WS_HEARTBEAT_PONG = '__chat_pong__';

  const conversationId = ref<string>('');
  const input = ref<Api.Chat.Input>({ message: '' });
  const list = ref<Api.Chat.Message[]>([]);
  const sessions = ref<Api.Chat.ConversationSession[]>([]);
  const sessionsLoading = ref(false);
  const messagesLoading = ref(false);
  const generating = computed(() => {
    const latest = list.value.at(-1);
    return latest?.role === 'assistant' && ['pending', 'loading'].includes(latest.status || '');
  });
  const switching = ref(false);
  const archived = computed(() =>
    sessions.value.some(s => s.conversationId === conversationId.value && s.status === 'ARCHIVED')
  );
  let historyRequest = 0;
  let sessionsRequest = 0;
  let selection = 0;
  let queuedSession = '';
  const activeTab = ref<'active' | 'archived'>('active');

  const store = useAuthStore();

  const sessionId = ref<string>('');
  const allowReconnect = ref(true);
  const authFailureNotified = ref(false);
  const handshakeConfirmed = ref(false);
  const intentionalDisconnect = ref(false);
  const rateLimitUntil = ref<number | null>(null);
  const rateLimitRemainingSeconds = ref(0);
  let rateLimitTimer: ReturnType<typeof setInterval> | null = null;

  function mapGenerationStatus(status?: Api.Chat.GenerationStatus): Api.Chat.Message['status'] {
    if (status === 'COMPLETED' || status === 'CANCELLED') {
      return 'finished';
    }
    if (status === 'FAILED') {
      return 'error';
    }
    if (status === 'STREAMING') {
      return 'loading';
    }
    return 'pending';
  }

  function findAssistantIndexByGenerationId(generationId?: string) {
    if (!generationId) {
      return -1;
    }
    for (let i = list.value.length - 1; i >= 0; i -= 1) {
      const item = list.value[i];
      if (item?.role === 'assistant' && item.generationId === generationId) {
        return i;
      }
    }
    return -1;
  }

  function getPendingGenerationId() {
    for (let i = list.value.length - 1; i >= 0; i -= 1) {
      const item = list.value[i];
      if (item?.role === 'assistant' && ['pending', 'loading'].includes(item.status || '') && item.generationId) {
        return item.generationId;
      }
    }
    return '';
  }

  function upsertGenerationSnapshot(snapshot: Api.Chat.GenerationSnapshot | null) {
    if (!snapshot || (conversationId.value && snapshot.conversationId !== conversationId.value)) {
      return;
    }
    if (!conversationId.value) conversationId.value = snapshot.conversationId;

    const assistantIndex = findAssistantIndexByGenerationId(snapshot.generationId);
    const nextStatus = mapGenerationStatus(snapshot.status);

    if (assistantIndex < 0 && generating.value) return;
    if (assistantIndex >= 0) {
      const assistant = list.value[assistantIndex];
      // 已完成的本地回复不能被更早发出的轮询或重连快照覆盖。
      if (assistant.status === 'finished' || assistant.status === 'error') return;
      assistant.content = snapshot.content || assistant.content || '';
      assistant.status = nextStatus;
      assistant.conversationId = snapshot.conversationId;
      assistant.timestamp ||= snapshot.updatedAt;
      if (snapshot.referenceMappings && Object.keys(snapshot.referenceMappings).length > 0) {
        assistant.referenceMappings = snapshot.referenceMappings;
      }
      return;
    }

    list.value.push({
      role: 'user',
      content: snapshot.question,
      conversationId: snapshot.conversationId,
      generationId: snapshot.generationId,
      timestamp: snapshot.createdAt
    });
    list.value.push({
      role: 'assistant',
      content: snapshot.content || '',
      status: nextStatus,
      conversationId: snapshot.conversationId,
      generationId: snapshot.generationId,
      timestamp: snapshot.updatedAt,
      referenceMappings: snapshot.referenceMappings
    });
  }

  async function fetchGenerationSnapshot(generationId: string) {
    if (!generationId) {
      return null;
    }
    const { error, data } = await request<Api.Chat.GenerationSnapshot | null>({
      url: `chat/generation/${generationId}`
    });
    if (error) {
      return null;
    }
    return data || null;
  }

  async function fetchActiveGenerationSnapshot() {
    const { error, data } = await request<Api.Chat.GenerationSnapshot | null>({
      url: 'chat/active-generation'
    });
    if (error) {
      return null;
    }
    return data || null;
  }

  async function syncGenerationAfterReconnect() {
    const current = selection;
    const pending = getPendingGenerationId();
    const snapshot = pending ? await fetchGenerationSnapshot(pending) : await fetchActiveGenerationSnapshot();
    if (current !== selection || switching.value || !snapshot) return;
    if (pending !== getPendingGenerationId() || messagesLoading.value) return;
    upsertGenerationSnapshot(snapshot);
  }

  async function loadSessions(preferredId?: string) {
    sessionsRequest += 1;
    const seq = sessionsRequest;
    sessionsLoading.value = true;
    const { error, data } = await request<Api.Chat.ConversationSession[]>({
      url: 'users/conversations'
    });
    if (seq !== sessionsRequest) return;
    sessionsLoading.value = false;
    if (error || !data) return;
    sessions.value = data;
    if (!conversationId.value && !switching.value && !list.value.length) {
      const firstActive =
        data.find(s => s.status === 'ACTIVE' && s.conversationId === preferredId) ??
        data.find(s => s.status === 'ACTIVE');
      if (firstActive) await switchSession(firstActive.conversationId);
    }
  }

  function selectConversation(id: string) {
    historyRequest += 1;
    messagesLoading.value = false;
    conversationId.value = id;
    list.value = [];
  }

  async function createNewSession() {
    if (switching.value) return false;
    selection += 1;
    const seq = selection;
    switching.value = true;
    const { error, data } = await request<Api.Chat.ConversationSession>({
      url: 'users/conversations',
      method: 'POST'
    });
    if (seq !== selection) return false;
    switching.value = false;
    const next = queuedSession;
    queuedSession = '';
    if (error || !data) {
      if (next) await switchSession(next);
      return false;
    }
    activeTab.value = 'active';
    selectConversation(data.conversationId);
    if (next) await switchSession(next);
    await loadSessions();
    return true;
  }

  async function switchSession(targetConversationId: string): Promise<void> {
    // 切换接口会修改服务端的当前会话。串行提交，只保留等待期间最后一次点击。
    if (switching.value) {
      queuedSession = targetConversationId;
      return;
    }
    if (targetConversationId === conversationId.value) return;
    selection += 1;
    const seq = selection;
    const target = sessions.value.find(s => s.conversationId === targetConversationId);
    // 归档会话只读，不能把服务端后续发送的目标切到归档记录。
    if (target?.status !== 'ARCHIVED') {
      switching.value = true;
      const { error } = await request({
        url: `users/conversations/${targetConversationId}/switch`,
        method: 'PUT'
      });
      if (seq !== selection) return;
      switching.value = false;
      const next = queuedSession;
      queuedSession = '';
      if (!error) selectConversation(targetConversationId);
      if (next && next !== conversationId.value) {
        await switchSession(next);
        if (conversationId.value !== targetConversationId) return;
      }
      if (error) return;
    } else {
      selectConversation(targetConversationId);
    }
    await loadMessages();
  }

  async function loadMessages(range?: [number, number] | null) {
    const cid = conversationId.value;
    if (!cid || generating.value) return;
    historyRequest += 1;
    const seq = historyRequest;
    messagesLoading.value = true;
    const { error, data } = await request<Api.Chat.Message[]>({
      url: 'users/conversation',
      params: {
        conversationId: cid,
        start_date: range ? dayjs(range[0]).format('YYYY-MM-DD') : undefined,
        end_date: range ? dayjs(range[1]).format('YYYY-MM-DD') : undefined
      }
    });
    // A → B → A 和同一会话快速改筛选条件时，仅凭会话编号无法排除旧响应。
    if (seq !== historyRequest || cid !== conversationId.value) return;
    messagesLoading.value = false;
    if (!error && data && !generating.value) list.value = data;
  }

  async function archiveSession(targetConversationId: string) {
    const { error } = await request({
      url: `users/conversations/${targetConversationId}/archive`,
      method: 'PUT'
    });
    if (!error) {
      if (targetConversationId === conversationId.value) {
        selection += 1;
        switching.value = false;
        queuedSession = '';
        selectConversation('');
      }
      await loadSessions();
    }
  }

  async function unarchiveSession(targetConversationId: string) {
    const { error } = await request({
      url: `users/conversations/${targetConversationId}/unarchive`,
      method: 'PUT'
    });
    if (!error) {
      if (targetConversationId === conversationId.value) {
        selectConversation('');
        activeTab.value = 'active';
        await loadSessions(targetConversationId);
      } else {
        await loadSessions();
      }
    }
  }

  const filteredSessions = computed(() => {
    return sessions.value.filter(s => s.status === (activeTab.value === 'archived' ? 'ARCHIVED' : 'ACTIVE'));
  });

  // ---- WebSocket ----

  const socketUrl = computed(() => {
    const token = store.token?.trim();
    if (!token) {
      return undefined;
    }
    return `/proxy-ws/chat/${encodeURIComponent(token)}`;
  });

  // 相同文本可以是两个独立分片，按每次 message 事件分发，不能监听字符串值变化。
  const wsData = shallowRef<MessageEvent>();
  const {
    status: wsStatus,
    send: rawWsSend,
    open: rawWsOpen,
    close: rawWsClose
  } = useWebSocket(socketUrl, {
    onMessage: (_, event) => {
      wsData.value = event;
    },
    immediate: false,
    autoConnect: false,
    heartbeat: {
      message: WS_HEARTBEAT_PING,
      responseMessage: WS_HEARTBEAT_PONG,
      interval: 20_000,
      pongTimeout: 10_000
    },
    autoReconnect: {
      retries: () => allowReconnect.value,
      delay: 1500
    },
    onConnected: () => {
      allowReconnect.value = true;
      authFailureNotified.value = false;
      intentionalDisconnect.value = false;
    },
    onDisconnected: (_, event) => {
      if (intentionalDisconnect.value) {
        intentionalDisconnect.value = false;
        allowReconnect.value = Boolean(socketUrl.value);
        return;
      }
      const closedBeforeHandshake = !handshakeConfirmed.value;
      const isAuthOrProtocolFailure = NON_RETRYABLE_CLOSE_CODES.has(event.code) || closedBeforeHandshake;
      allowReconnect.value = !isAuthOrProtocolFailure;
      if (isAuthOrProtocolFailure && !authFailureNotified.value) {
        authFailureNotified.value = true;
        window.$message?.error('聊天连接鉴权失败，请重新登录后再试');
      }
    }
  });

  function syncRateLimitCountdown() {
    if (!rateLimitUntil.value) {
      rateLimitRemainingSeconds.value = 0;
      return;
    }
    const remainingMs = rateLimitUntil.value - Date.now();
    rateLimitRemainingSeconds.value = Math.max(0, Math.ceil(remainingMs / 1000));
    if (remainingMs <= 0) {
      clearRateLimitCountdown();
    }
  }

  function clearRateLimitTimer() {
    if (rateLimitTimer !== null) {
      window.clearInterval(rateLimitTimer);
      rateLimitTimer = null;
    }
  }

  function clearRateLimitCountdown() {
    clearRateLimitTimer();
    rateLimitUntil.value = null;
    rateLimitRemainingSeconds.value = 0;
  }

  function startRateLimitCountdown(retryAfterSeconds: number) {
    const normalizedSeconds = Math.max(0, Math.ceil(retryAfterSeconds));
    if (normalizedSeconds <= 0) {
      clearRateLimitCountdown();
      return;
    }
    rateLimitUntil.value = Date.now() + normalizedSeconds * 1000;
    syncRateLimitCountdown();
    clearRateLimitTimer();
    rateLimitTimer = setInterval(syncRateLimitCountdown, 1000);
  }

  function resetConnectionState() {
    handshakeConfirmed.value = false;
    sessionId.value = '';
    authFailureNotified.value = false;
  }

  function wsOpen() {
    if (!socketUrl.value) {
      return;
    }
    resetConnectionState();
    allowReconnect.value = true;
    intentionalDisconnect.value = wsStatus.value === 'OPEN' || wsStatus.value === 'CONNECTING';
    rawWsOpen();
  }

  function wsClose(code?: number, reason?: string) {
    intentionalDisconnect.value = true;
    allowReconnect.value = false;
    rawWsClose(code, reason);
  }

  function handleAuthReset() {
    clearRateLimitCountdown();
    resetConnectionState();
    selection += 1;
    sessionsRequest += 1;
    sessionsLoading.value = false;
    switching.value = false;
    queuedSession = '';
    selectConversation('');
    wsData.value = undefined;
    input.value = { message: '' };
    sessions.value = [];
    wsClose(1000, 'auth-reset');
  }

  watch(
    socketUrl,
    url => {
      resetConnectionState();
      if (!url) {
        wsClose();
        clearRateLimitCountdown();
        return;
      }
      wsOpen();
    },
    { immediate: true }
  );

  watch(wsData, val => {
    if (!val) return;
    try {
      const data = JSON.parse(val.data);
      if (data.type === 'connection' && data.sessionId) {
        handshakeConfirmed.value = true;
        sessionId.value = data.sessionId;
        syncGenerationAfterReconnect().catch(() => {});
      }
    } catch {
      // Ignore JSON parse errors for non-JSON messages
    }
  });

  const scrollToBottom = ref<null | (() => void)>(null);
  const isRateLimited = computed(() => rateLimitRemainingSeconds.value > 0);
  const connectionStatus = computed(() => {
    if (wsStatus.value === 'CONNECTING' && handshakeConfirmed.value) {
      return 'RECONNECTING';
    }
    return wsStatus.value;
  });

  return {
    input,
    conversationId,
    list,
    sessions,
    sessionsLoading,
    messagesLoading,
    generating,
    switching,
    archived,
    activeTab,
    filteredSessions,
    connectionStatus,
    isRateLimited,
    rateLimitRemainingSeconds,
    wsStatus,
    wsData,
    wsSend: rawWsSend,
    wsOpen,
    wsClose,
    sessionId,
    scrollToBottom,
    clearRateLimitCountdown,
    startRateLimitCountdown,
    handleAuthReset,
    fetchGenerationSnapshot,
    upsertGenerationSnapshot,
    syncGenerationAfterReconnect,
    loadSessions,
    createNewSession,
    switchSession,
    loadMessages,
    archiveSession,
    unarchiveSession
  };
});
