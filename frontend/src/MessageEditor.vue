<script setup>
import { ref, watch } from 'vue'

// 与 TiktokCreatorClient.NATIVE_SPARK 一致。沿用消息字段，定时、重试和历史记录也保留类型。
const spark = '【抖音原生大火花】'
const message = defineModel({ type: String, required: true })
const text = ref('续火花')
watch(message, value => {
  if (value !== spark) text.value = value
}, { immediate: true })
</script>

<template>
  <div class="message-editor">
    <el-radio-group :model-value="message === spark" @change="native => message = native ? spark : text">
      <el-radio-button :value="false">文字</el-radio-button>
      <el-radio-button :value="true">🔥 原生大火花</el-radio-button>
    </el-radio-group>
    <el-input v-if="message !== spark" v-model="message" maxlength="100" show-word-limit />
    <small v-else>从抖音表情面板直接发送，不附带文字。</small>
  </div>
</template>

<style scoped>
.message-editor { display: grid; gap: 10px; width: 100%; }
small { color: var(--el-text-color-secondary); line-height: 1.5; }
</style>
