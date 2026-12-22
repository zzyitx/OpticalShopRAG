<script setup lang="ts">
import { enableStatusOptions } from '@/constants/common';

defineOptions({
  name: 'UserSearch'
});

const emit = defineEmits<{
  search: [];
}>();

const { formRef } = useNaiveForm();

const model = defineModel<Api.User.SearchParams>('model', { required: true });

const KEYWORD_SEARCH_DEBOUNCE_MS = 300;
let keywordSearchTimer: number | undefined;

function clearKeywordSearchTimer() {
  if (keywordSearchTimer !== undefined) {
    window.clearTimeout(keywordSearchTimer);
    keywordSearchTimer = undefined;
  }
}

// 表格负责首次加载和翻页。只监听筛选字段，连续输入关键词时合并请求。
watch([() => model.value.keyword, () => model.value.orgTag, () => model.value.status], (newValues, oldValues) => {
  clearKeywordSearchTimer();
  const keyword = newValues[0];
  const orgTagChanged = newValues[1] !== oldValues[1];
  const statusChanged = newValues[2] !== oldValues[2];

  if (!keyword || orgTagChanged || statusChanged) {
    emit('search');
    return;
  }

  keywordSearchTimer = window.setTimeout(() => {
    keywordSearchTimer = undefined;
    emit('search');
  }, KEYWORD_SEARCH_DEBOUNCE_MS);
});

onBeforeUnmount(clearKeywordSearchTimer);
</script>

<template>
  <NCard :bordered="false" size="small" class="rd-full px-6">
    <NForm ref="formRef" :model="model" label-placement="left" :show-feedback="false" inline>
      <NFormItem label="关键词" path="keyword">
        <NInput v-model:value="model.keyword" placeholder="请输入关键词" clearable />
      </NFormItem>
      <NFormItem label="组织标签" path="orgTag">
        <OrgTagCascader v-model:value="model.orgTag" clearable class="w-200px!" />
      </NFormItem>
      <NFormItem label="启用状态" path="status">
        <NSelect
          v-model:value="model.status"
          placeholder="请选择启用状态"
          :options="enableStatusOptions"
          clearable
          class="w-200px!"
        />
      </NFormItem>
    </NForm>
  </NCard>
</template>

<style scoped></style>
