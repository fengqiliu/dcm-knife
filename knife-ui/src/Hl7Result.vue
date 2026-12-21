<script setup>
import { computed } from 'vue'
import Hl7MessageView from './Hl7MessageView.vue'

/** HL7 发送任务的结果，每条消息一项。 */
const props = defineProps({ task: { type: Object, required: true } })
const result = computed(() => props.task.result)
const outcomes = {
  ACCEPTED: ['已接受', 'good'], REJECTED: ['被拒绝', 'bad'], UNKNOWN: ['结果未知', 'unknown'], NOT_SENT: ['未发送', 'pending']
}
const fileName = path => String(path || '').split(/[\\/]/).pop()
</script>

<template>
  <div class="hl7-result">
    <p v-if="task.state === 'RUNNING'" class="feedback" role="status">
      正在发送并等待应答… {{ task.done }}<template v-if="task.total"> / {{ task.total }}</template></p>
    <template v-if="result">
      <p>接受 {{ result.accepted }} · 拒绝 {{ result.rejected }} · 结果未知 {{ result.unknown }} · 未发送 {{ result.notSent }}</p>
      <p v-if="result.unknown" class="feedback warning">
        <strong>有 {{ result.unknown }} 条消息已发出，但没有收到有效应答。</strong>
        <small>对方可能已经处理。请先在对方系统核对，不要直接重发，以免重复登记。</small>
      </p>
      <ol class="items">
        <li v-for="(item, i) in result.items" :key="i" :class="outcomes[item.outcome][1]">
          <strong>{{ outcomes[item.outcome][0] }}</strong>
          <span class="mono">{{ item.type || '类型缺少' }}</span>
          <span>控制 ID <span class="mono">{{ item.controlId || '缺少' }}</span></span>
          <span v-if="item.ack">应答 <span class="mono">{{ item.ack.code }}</span> {{ item.ack.messageZh }}</span>
          <span class="muted" :title="item.path">{{ fileName(item.path) }} 第 {{ item.index }} 条</span>
          <small v-if="item.error">{{ item.error.message }}<template v-if="item.error.hint">。{{ item.error.hint }}</template></small>
          <details v-if="item.ack" :open="item.outcome !== 'ACCEPTED' && result.items.length === 1">
            <summary>查看应答消息</summary>
            <Hl7MessageView :message="item.ack.message" />
          </details>
        </li>
      </ol>
    </template>
  </div>
</template>

<style scoped>
.hl7-result { min-width: 0; }
.hl7-result p { font-size: 14px; overflow-wrap: anywhere; }
.items { list-style: none; padding: 0; margin: 0 0 12px; display: grid; gap: 8px; }
.items li { display: flex; flex-wrap: wrap; gap: 4px 14px; align-items: baseline; padding: 10px 12px; min-width: 0;
  border-radius: 8px; background: #f6f9fd; font-size: 14px; border-left: 4px solid var(--line); }
.items li.good { border-left-color: #17674c; }
.items li.bad { border-left-color: #962b33; }
.items li.unknown { border-left-color: #b86a00; background: #fff9ef; }
.items li.bad strong { color: #962b33; }
.items li.unknown strong { color: #854600; }
.items small, .items details { flex-basis: 100%; min-width: 0; }
.items small { color: var(--muted); }
.items summary { cursor: pointer; color: var(--blue); }
</style>
