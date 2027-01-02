<script setup lang="ts">
import { useResizeObserver } from '@vueuse/core';
import type { ScrollbarInst } from 'naive-ui';
import { VueMarkdownItProvider } from '@/vendor/vue-markdown-shiki';
import ChatMessage from './chat-message.vue';

const props = defineProps<{
  messages: Api.Chat.Message[];
  loading: boolean;
  sessionId?: string;
  queryForMessage?: (index: number) => string;
  contentClass?: string;
}>();

// 首批约六轮问答。更早的消息保留在原数组，按需挂载 Markdown 和操作按钮。
const batchSize = 12;
const start = ref(0);
const visibleMessages = computed(() => props.messages.slice(start.value));
const scrollbar = ref<ScrollbarInst>();
const body = ref<HTMLElement>();
let followLatest = true;
let lastScrollTop = 0;
let anchor: { node: HTMLElement; top: number } | undefined;

function syncPosition() {
  if (anchor) {
    // 以原首条消息为锚点。Markdown 异步排版之后只补偿新增的高度。
    scrollbar.value?.scrollBy({ top: anchor.node.getBoundingClientRect().top - anchor.top });
    anchor = undefined;
  } else if (followLatest && body.value) {
    scrollbar.value?.scrollTo({ top: body.value.scrollHeight });
  }
}

useResizeObserver(body, syncPosition);

watch(
  [() => props.messages, () => props.messages.length],
  ([messages, length], [previous]) => {
    // 切换会话、用户或日期会替换整个数组。发送则只追加，保留已展开的历史。
    if (messages !== previous) {
      start.value = Math.max(0, length - batchSize);
      lastScrollTop = 0;
    } else if (!followLatest) {
      // 本地发送会追加尚无任务编号的待答占位。重连补入回答或停止时移除占位都应保留回看位置。
      const latest = messages.at(-1);
      if (latest?.status !== 'pending' || latest.generationId) return;
    }
    followLatest = true;
    anchor = undefined;
    nextTick(syncPosition);
  },
  { immediate: true }
);

function revealEarlier(index: number) {
  if (!start.value) return;
  const node = body.value?.querySelector<HTMLElement>('[data-message-index]');
  if (!node) return;
  anchor = { node, top: node.getBoundingClientRect().top };
  followLatest = false;
  start.value = Math.max(0, index);
}

function expandAll() {
  // 按钮展开后会消失，把焦点留给消息区，便于继续用 Home、PageUp 回看。
  body.value?.focus({ preventScroll: true });
  revealEarlier(0);
}

function handleScroll(event: Event) {
  const view = event.target as HTMLElement;
  // 异步排版也可能触发 scroll，只有向上移动才表示用户离开了末尾。
  const atBottom = view.scrollHeight - view.scrollTop - view.clientHeight <= 2;
  if (atBottom || view.scrollTop < lastScrollTop) followLatest = atBottom;
  lastScrollTop = view.scrollTop;
  if (view.scrollTop <= 1 && !followLatest) revealEarlier(start.value - batchSize);
}
</script>

<template>
  <div class="h-full min-h-0 flex flex-col">
    <div v-if="start" class="flex items-center justify-center gap-3 py-1 text-12px color-gray-500">
      <span>向上滚动查看更早的 {{ start }} 条消息</span>
      <NButton text type="primary" size="tiny" @click="expandAll">展开全部以便页内查找</NButton>
    </div>
    <NScrollbar ref="scrollbar" class="flex-1" @scroll="handleScroll">
      <NSpin :show="loading">
        <div ref="body" :class="contentClass" role="region" aria-label="消息列表" tabindex="0">
          <VueMarkdownItProvider>
            <ChatMessage
              v-for="(item, index) in visibleMessages"
              :key="start + index"
              :data-message-index="start + index"
              :msg="item"
              :session-id="sessionId"
              :retrieval-query-fallback="queryForMessage?.(start + index)"
            />
          </VueMarkdownItProvider>
          <slot v-if="!messages.length" />
        </div>
      </NSpin>
    </NScrollbar>
  </div>
</template>
