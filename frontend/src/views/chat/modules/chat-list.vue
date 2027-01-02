<script setup lang="ts">
import MessageHistory from './message-history.vue';

defineOptions({
  name: 'ChatList'
});

const chatStore = useChatStore();
const { list, sessionId, conversationId, messagesLoading: loading } = storeToRefs(chatStore);

const range = ref<[number, number] | null>(null);

function getRetrievalQueryFallback(index: number) {
  for (let i = index - 1; i >= 0; i -= 1) {
    const candidate = list.value[i];
    if (candidate?.role === 'user') {
      return candidate.content || '';
    }
  }
  return '';
}

// 切换会话由 store 发起唯一一次请求，日期变化才重新加载。
watch(conversationId, () => {
  range.value = null;
});

function filterHistory(value: [number, number] | null) {
  range.value = value;
  chatStore.loadMessages(value);
}

const showEmpty = computed(() => !loading.value && list.value.length === 0);
</script>

<template>
  <Suspense>
    <div class="h-0 flex flex-col flex-1">
      <Teleport defer to="#header-extra">
        <div v-if="!showEmpty || range" class="flex items-center px-4">
          <NForm label-placement="left" :show-feedback="false" inline>
            <NFormItem label="时间" size="small">
              <NDatePicker
                :disabled="chatStore.generating"
                :value="range"
                type="daterange"
                clearable
                size="small"
                @update:value="filterHistory"
              />
            </NFormItem>
          </NForm>
        </div>
      </Teleport>

      <div v-if="showEmpty" class="flex flex-col flex-1 items-center justify-center gap-4">
        <div class="h-20 w-20 flex items-center justify-center rounded-2xl bg-[rgb(var(--primary-color)/0.08)]">
          <icon-material-symbols:chat-outline-rounded class="text-36px text-[rgb(var(--primary-color)/0.5)]" />
        </div>
        <div class="text-15px color-#aaa font-500">
          {{ conversationId ? '开始新对话' : '选择或创建一个对话' }}
        </div>
        <div class="text-12px color-#bbb">在左侧选择一个对话，或点击「新对话」开始</div>
      </div>

      <MessageHistory
        v-else
        class="flex-1"
        content-class="mx-auto max-w-[960px] w-full px-4"
        :messages="list"
        :loading="loading"
        :session-id="sessionId"
        :query-for-message="getRetrievalQueryFallback"
      />
    </div>
  </Suspense>
</template>
