<script setup lang="ts">
const chatStore = useChatStore();
const {
  connectionStatus,
  input,
  isRateLimited,
  list,
  generating: isSending,
  rateLimitRemainingSeconds,
  wsData
} = storeToRefs(chatStore);

function buildWsErrorMessage(data: Record<string, any>) {
  if (data.code === 429) {
    const retryAfterSeconds = Number(data.retryAfterSeconds || 0);
    const baseMessage = data.message || '聊天请求过于频繁';

    if (retryAfterSeconds > 0) {
      return `${baseMessage}，请在 ${retryAfterSeconds} 秒后重试`;
    }

    return `${baseMessage}，请稍后再试`;
  }

  if (typeof data.error === 'string' && data.error.trim()) {
    return data.error.trim();
  }

  if (typeof data.message === 'string' && data.message.trim()) {
    return data.message.trim();
  }

  return '服务器繁忙，请稍后再试';
}

const latestMessage = computed(() => {
  return list.value[list.value.length - 1] ?? {};
});

let generationStatusTimer: number | null = null;
let lastStreamContentLength = 0;
let lastStreamContentChangedAt = 0;

const sendDisabled = computed(() => {
  if (chatStore.archived || chatStore.switching || chatStore.messagesLoading || connectionStatus.value !== 'OPEN') {
    return true;
  }
  if (isSending.value) {
    return !latestMessage.value.generationId;
  }
  if (isRateLimited.value) {
    return true;
  }
  return !input.value.message.trim();
});

const connectionText = computed(() => {
  if (connectionStatus.value === 'OPEN') {
    return '已连接';
  }
  if (connectionStatus.value === 'RECONNECTING') {
    return '重连中';
  }
  if (connectionStatus.value === 'CONNECTING') {
    return '连接中';
  }
  return '未连接';
});

const cooldownText = computed(() => {
  if (!isRateLimited.value) {
    return '';
  }
  return `${rateLimitRemainingSeconds.value} 秒后可重新发送`;
});

function findAssistantMessage(generationId?: string) {
  if (!generationId) return null;
  return list.value.findLast(item => item.role === 'assistant' && item.generationId === generationId);
}

function handleStartPayload(assistant: Api.Chat.Message, payload: Record<string, any>) {
  assistant.generationId = payload.generationId || assistant.generationId;
  assistant.conversationId = payload.conversationId || assistant.conversationId;
  if (!assistant.timestamp && payload.timestamp) {
    assistant.timestamp = new Date(payload.timestamp).toISOString();
  }
}

function handleCompletionPayload(assistant: Api.Chat.Message, payload: Record<string, any>) {
  if (payload.status === 'finished' && assistant.status !== 'error') {
    assistant.status = 'finished';
  } else if (payload.status === 'failed') {
    assistant.status = 'error';
  }

  if (payload.persistenceDegraded) {
    window.$message?.warning(payload.persistenceWarning || '本次回复未能保存，刷新后可能无法在历史中找到。');
  }
  if (payload.referenceMappings) {
    assistant.referenceMappings = payload.referenceMappings;
  }
  updateExecutingToolStatus(assistant, 'success');
  stopGenerationStatusMonitor();
  chatStore.loadSessions();
}

function handleStopPayload(assistant: Api.Chat.Message) {
  if (assistant.status !== 'error') {
    assistant.status = 'finished';
  }
  updateExecutingToolStatus(assistant, 'success');
  stopGenerationStatusMonitor();
}

function handleErrorPayload(assistant: Api.Chat.Message, payload: Record<string, any>) {
  if (Number(payload.code) === 429) {
    chatStore.startRateLimitCountdown(Number(payload.retryAfterSeconds || 0));
  }

  const message = buildWsErrorMessage(payload);
  assistant.status = 'error';
  assistant.content = message;
  updateExecutingToolStatus(assistant, 'failed');
  stopGenerationStatusMonitor();

  if (Number(payload.code) === 429) {
    window.$message?.warning(message);
  } else {
    window.$message?.error(message);
  }
}

function handleChunkPayload(assistant: Api.Chat.Message, payload: Record<string, any>) {
  assistant.status = 'loading';
  assistant.content += payload.chunk;
  lastStreamContentLength = assistant.content.length;
  lastStreamContentChangedAt = Date.now();
}

function stopGenerationStatusMonitor() {
  if (generationStatusTimer !== null) {
    window.clearInterval(generationStatusTimer);
    generationStatusTimer = null;
  }
}

function startGenerationStatusMonitor() {
  stopGenerationStatusMonitor();
  const assistant = latestMessage.value;
  const isCurrentAnswer = () => assistant === latestMessage.value && isSending.value;
  let inFlight = false;
  lastStreamContentLength = 0;
  lastStreamContentChangedAt = Date.now();
  const timer = window.setInterval(async () => {
    if (!isCurrentAnswer()) {
      stopGenerationStatusMonitor();
      return;
    }
    if (Date.now() - lastStreamContentChangedAt > 130_000) {
      assistant.status = 'error';
      updateExecutingToolStatus(assistant, 'failed');
      window.$message?.warning('长时间未收到回复，请重新加载会话确认生成结果。');
      stopGenerationStatusMonitor();
      return;
    }
    if (assistant.content.length !== lastStreamContentLength) {
      lastStreamContentLength = assistant.content.length;
      lastStreamContentChangedAt = Date.now();
      return;
    }
    if (Date.now() - lastStreamContentChangedAt < 8000) {
      return;
    }

    // 慢请求只阻止本轮重复轮询，超时检查和重连补查仍独立执行。
    const generationId = assistant.generationId;
    if (!generationId || inFlight) return;
    let snapshot: Api.Chat.GenerationSnapshot | null;
    inFlight = true;
    try {
      snapshot = await chatStore.fetchGenerationSnapshot(generationId);
    } finally {
      inFlight = false;
    }

    // 等待期间可能已卸载、切换会话，或由 WebSocket 结束了这条回答。
    if (
      generationStatusTimer !== timer ||
      !isCurrentAnswer() ||
      assistant.generationId !== generationId ||
      snapshot?.generationId !== generationId ||
      snapshot.status === 'STREAMING'
    ) {
      return;
    }
    chatStore.upsertGenerationSnapshot(snapshot);
    const refreshedAssistant = findAssistantMessage(snapshot.generationId);
    if (refreshedAssistant?.status === 'finished') {
      updateExecutingToolStatus(refreshedAssistant, 'success');
      stopGenerationStatusMonitor();
    } else if (refreshedAssistant?.status === 'error') {
      updateExecutingToolStatus(refreshedAssistant, 'failed');
      stopGenerationStatusMonitor();
    }
  }, 2000);
  generationStatusTimer = timer;
}

function updateExecutingToolStatus(assistant: Api.Chat.Message, status: Api.Chat.AgentToolEvent['status']) {
  if (!assistant.toolEvents?.length) {
    return;
  }

  let changed = false;
  const timestamp = Date.now();
  const toolEvents = assistant.toolEvents.map(event => {
    if (event.status !== 'executing') {
      return event;
    }
    changed = true;
    return {
      ...event,
      status,
      timestamp
    };
  });

  if (changed) {
    assistant.toolEvents = toolEvents;
  }
}

function handleToolCallPayload(assistant: Api.Chat.Message, payload: Record<string, any>) {
  const id = typeof payload.toolCallId === 'string' ? payload.toolCallId : '';
  const tool = typeof payload.tool === 'string' ? payload.tool : '';
  const status = typeof payload.status === 'string' ? payload.status : 'executing';
  if (!tool || !['executing', 'success', 'failed'].includes(status)) {
    return;
  }

  assistant.status = 'loading';
  assistant.toolEvents ||= [];
  const event = {
    id,
    tool,
    status: status as Api.Chat.AgentToolEvent['status'],
    timestamp: Number(payload.timestamp || Date.now())
  };

  const matchEvent = (item: Api.Chat.AgentToolEvent) => {
    if (id && item.id) {
      return item.id === id;
    }
    if (!id && !item.id) {
      return item.tool === tool;
    }
    return false;
  };

  if (assistant.toolEvents.some(matchEvent)) {
    assistant.toolEvents = assistant.toolEvents.map(item => (matchEvent(item) ? event : item));
  } else {
    assistant.toolEvents = [...assistant.toolEvents, event];
  }
}

function matchesCurrentAnswer(assistant: Api.Chat.Message, payload: Record<string, any>) {
  if (!isSending.value) return false;
  if (payload.conversationId && chatStore.conversationId && payload.conversationId !== chatStore.conversationId) {
    return false;
  }
  if (assistant.generationId) return assistant.generationId === payload.generationId;

  // 只有首个 start 能认领待答占位。服务端在生成前拒绝请求时，错误帧还没有任务编号。
  if (payload.type === 'start') return Boolean(payload.generationId);
  return !payload.generationId && Boolean(payload.error || Number(payload.code) >= 400);
}

watch(
  wsData,
  val => {
    if (!val) return;

    let payload: Record<string, any>;

    try {
      payload = JSON.parse(val.data);
    } catch {
      return;
    }

    const assistant = latestMessage.value;
    if (!payload || !matchesCurrentAnswer(assistant, payload)) return;
    if (payload.type === 'start') {
      if (payload.conversationId) chatStore.conversationId = payload.conversationId;
      handleStartPayload(assistant, payload);
      return;
    }

    if (payload.type === 'completion') {
      handleCompletionPayload(assistant, payload);
      return;
    }

    if (payload.type === 'tool_call') {
      handleToolCallPayload(assistant, payload);
      return;
    }

    if (payload.type === 'stop') {
      handleStopPayload(assistant);
      return;
    }

    if (payload.error || Number(payload.code) >= 400) {
      handleErrorPayload(assistant, payload);
      return;
    }

    if (payload.chunk) {
      handleChunkPayload(assistant, payload);
    }
  },
  { flush: 'sync' }
);

const handleSend = async () => {
  if (isRateLimited.value) {
    window.$message?.warning(`当前发送受限，${cooldownText.value}`);
    return;
  }

  if (sendDisabled.value) return;
  if (isSending.value) {
    const target = latestMessage.value;
    const { error, data: tokenData } = await request<Api.Chat.Token>({
      url: 'chat/websocket-token'
    });
    // 取停止令牌期间可能切换会话、收到完成帧或发起新一轮请求。
    if (error || !tokenData || latestMessage.value !== target || !isSending.value) return;
    const sent = chatStore.wsSend(
      JSON.stringify({ type: 'stop', generationId: target.generationId, _internal_cmd_token: tokenData.cmdToken }),
      false
    );
    if (sent) {
      handleStopPayload(target);
      if (!target.content) list.value.pop();
    }
    return;
  }

  // 不将离线消息加入跨连接缓冲区。
  if (!chatStore.wsSend(input.value.message, false)) return;
  list.value.push({
    content: input.value.message,
    role: 'user'
  });
  list.value.push({
    content: '',
    role: 'assistant',
    status: 'pending',
    conversationId: chatStore.conversationId,
    toolEvents: []
  });
  input.value.message = '';
  startGenerationStatusMonitor();
};

const inputRef = ref();
const insertNewline = () => {
  const textarea = inputRef.value;
  const start = textarea.selectionStart;
  const end = textarea.selectionEnd;

  input.value.message = `${input.value.message.substring(0, start)}\n${input.value.message.substring(end)}`;

  nextTick(() => {
    textarea.selectionStart = start + 1;
    textarea.selectionEnd = start + 1;
    textarea.focus();
  });
};

const handShortcut = (e: KeyboardEvent) => {
  if (!e.isComposing && e.key === 'Enter') {
    e.preventDefault();

    if (!e.shiftKey && !e.ctrlKey) {
      handleSend();
    } else insertNewline();
  }
};

onUnmounted(() => {
  stopGenerationStatusMonitor();
});
</script>

<template>
  <div class="relative shrink-0 bg-white px-4 pb-3 pt-2 dark:bg-[#1c1c1c]">
    <div
      class="pointer-events-none absolute inset-x-0 h-6 from-white/95 to-transparent bg-gradient-to-t -top-6 dark:from-[#1c1c1c]/95"
    />
    <div
      class="chat-input-shell mx-auto max-w-[960px] w-full flex items-end gap-2 rounded-2xl bg-white px-3.5 py-2.5 dark:bg-[#1f1f1f]"
    >
      <textarea
        ref="inputRef"
        v-model.trim="input.message"
        :disabled="chatStore.archived"
        placeholder="给 派聪明 发送消息，Enter 发送，Shift+Enter 换行"
        class="max-h-32 min-h-6 w-full flex-1 resize-none border-none bg-transparent py-1 text-14px color-#333 caret-[rgb(var(--primary-color))] outline-none placeholder:text-#bbb dark:color-#e1e1e1 dark:placeholder:text-#555"
        @keydown="handShortcut"
      />
      <NButton
        :disabled="sendDisabled"
        class="shrink-0 self-end"
        size="small"
        circle
        :type="isSending ? 'warning' : 'primary'"
        @click="handleSend"
      >
        <template #icon>
          <icon-material-symbols:stop-rounded v-if="isSending" class="text-16px" />
          <icon-material-symbols:arrow-upward-rounded v-else class="text-16px" />
        </template>
      </NButton>
    </div>
    <div class="mx-auto mt-1.5 max-w-[960px] w-full flex items-center justify-between px-1">
      <div class="flex items-center gap-2">
        <div class="flex items-center gap-1">
          <span
            class="inline-block h-1.5 w-1.5 rounded-full"
            :class="{
              'bg-green-500': connectionStatus === 'OPEN',
              'bg-yellow-500 animate-pulse': connectionStatus === 'CONNECTING' || connectionStatus === 'RECONNECTING',
              'bg-red-400': connectionStatus === 'CLOSED'
            }"
          />
          <span class="text-11px color-#aaa">{{ connectionText }}</span>
        </div>
        <span v-if="isRateLimited" class="text-11px text-[rgb(var(--primary-color))]">
          {{ cooldownText }}
        </span>
      </div>
      <span class="text-11px color-#bbb">Shift+Enter 换行</span>
    </div>
  </div>
</template>

<style scoped>
.chat-input-shell {
  border: 1px solid rgba(15, 23, 42, 0.12);
  box-shadow:
    0 1px 2px rgba(15, 23, 42, 0.04),
    0 6px 18px rgba(15, 23, 42, 0.04);
  transition:
    border-color 0.18s ease,
    box-shadow 0.18s ease,
    background-color 0.18s ease;
}

.chat-input-shell:focus-within {
  border-color: rgb(var(--primary-color) / 0.38);
  box-shadow:
    0 1px 2px rgba(15, 23, 42, 0.04),
    0 8px 24px rgba(15, 23, 42, 0.06);
}

.dark .chat-input-shell {
  border-color: rgba(255, 255, 255, 0.1);
  box-shadow: none;
}
</style>
