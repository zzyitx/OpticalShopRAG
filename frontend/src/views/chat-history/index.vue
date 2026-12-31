<script setup lang="ts">
import MessageHistory from '../chat/modules/message-history.vue';

defineOptions({
  name: 'ChatHistory'
});

const list = ref<Api.Chat.Message[]>([]);
const loading = ref(false);

const range = ref<[number, number] | null>(null);
const userId = ref<number | null>(null);

const params = computed(() => {
  const query: {
    userid?: number;
    start_date?: string;
    end_date?: string;
  } = {};

  if (userId.value !== null) {
    query.userid = userId.value;
  }

  if (range.value) {
    query.start_date = dayjs(range.value[0]).format('YYYY-MM-DD');
    query.end_date = dayjs(range.value[1]).format('YYYY-MM-DD');
  }

  return query;
});

watch(
  params,
  async (query, _, onCleanup) => {
    let stale = false;
    onCleanup(() => {
      stale = true;
    });
    loading.value = true;
    list.value = [];
    const { error, data } = await request<Api.Chat.Message[]>({
      url: 'admin/conversation',
      params: query
    });
    if (stale) return;
    if (!error && data) list.value = data;
    loading.value = false;
  },
  { immediate: true }
);
</script>

<template>
  <div class="h-full">
    <Teleport defer to="#header-extra">
      <div class="px-10">
        <NForm :model="params" label-placement="left" :show-feedback="false" inline>
          <NFormItem label="用户">
            <TheSelect
              v-model:value="userId"
              url="admin/users/list"
              :params="{ page: 1, size: 999 }"
              search-key="keyword"
              key-field="content"
              value-field="userId"
              label-field="username"
              class="clear w-200px!"
              placeholder="全部用户"
            />
          </NFormItem>
          <NFormItem label="时间">
            <NDatePicker v-model:value="range" type="daterange" class="clear" clearable />
          </NFormItem>
        </NForm>
      </div>
    </Teleport>
    <MessageHistory :messages="list" :loading="loading">
      <NEmpty v-if="!loading" description="暂无数据" class="mt-60" />
    </MessageHistory>
  </div>
</template>
