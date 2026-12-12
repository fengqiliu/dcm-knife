<script setup>
import { computed, ref } from 'vue'
import { request } from './api.js'

const props = defineProps({ task: Object })
const emit = defineEmits(['select'])
const transfer = computed(() => props.task.transfer)
const batch = computed(() => transfer.value.batch)
const pending = computed(() => transfer.value.pending)
const running = computed(() => props.task.state === 'RUNNING')
const entries = computed(() => transfer.value.retryRows.map(i => i + 1).join('、'))
const retryDialog = ref(null)
const required = ref([])
const confirmed = ref([])
const busy = ref(false)
const error = ref('')
const done = computed(() => pending.value ? pending.value.completed + pending.value.warning + pending.value.failed : 0)
const speed = computed(() => {
  const t = transfer.value
  const count = props.task.kind === 'get' ? t.received : t.completed + (pending.value?.completed || 0)
  return t.elapsedMs > 0 && count ? (count * 1000 / t.elapsedMs).toFixed(2) : '—'
})

async function review() {
  busy.value = true
  error.value = ''
  confirmed.value = []
  try {
    const { destination, source } = batch.value
    required.value = destination ? (await request('/api/nodes')).filter(n => n.production &&
      (n.name === source || n.aet.trim().toUpperCase() === destination.toUpperCase())) : []
    retryDialog.value.showModal()
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

async function retry() {
  if (busy.value) return
  busy.value = true
  try {
    const next = await request('/api/query/retry', 'POST', {
      taskId: props.task.id, confirmations: confirmed.value,
    })
    retryDialog.value.close()
    emit('select', next.id)
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="transfer">
    <div v-if="running && transfer.row != null" class="live">
      <strong>当前查询结果第 {{ transfer.row + 1 }} 条 · 影像子操作</strong>
      <template v-if="pending">
        <progress v-if="pending.remainingKnown && done + pending.remaining" :value="done" :max="done + pending.remaining" />
        <p>完成 {{ pending.completed }} · 剩余 {{ pending.remainingKnown ? pending.remaining : '未知' }}
          · 警告 {{ pending.warning }} · 失败 {{ pending.failed }}</p>
      </template>
      <p v-else>等待对端响应，部分设备仅返回最终结果。</p>
    </div>
    <p>耗时 {{ (transfer.elapsedMs / 1000).toFixed(1) }} 秒 ·
      <template v-if="task.kind === 'get'">已收 {{ transfer.received }} 个文件 · 重复替换 {{ transfer.duplicates }} 个 · </template>
      {{ task.kind === 'get' ? '平均收图' : '对端平均完成' }} {{ speed }} 个/秒
    </p>
    <p v-if="!running">对端累计完成 {{ transfer.completed }} · 警告 {{ transfer.warnings }} · 失败 {{ transfer.failedInstances }}</p>
    <p v-if="running && transfer.stopRequested" role="status" class="feedback warning">
      {{ transfer.cancel === 'SENT' ? '已发送 C-CANCEL，等待对端最终响应。' :
        transfer.cancel === 'SEND_FAILED' ? '取消发送失败，等待关联结束。' : '已请求停止，后续记录将不再发起。' }}
    </p>
    <p v-if="transfer.unstarted.length">未执行的结果行：{{ transfer.unstarted.map(i => i + 1).join('、') }}</p>
    <template v-if="!running && batch && transfer.retryRows.length">
      <button v-if="transfer.retryTaskId" @click="emit('select', transfer.retryTaskId)">查看重试任务</button>
      <button v-else :disabled="busy" @click="review">重试未完成记录（{{ transfer.retryRows.length }}）</button>
      <p v-if="error && !retryDialog?.open" role="alert" class="feedback failure">{{ error }}</p>
      <dialog ref="retryDialog" aria-label="确认重试" @cancel="busy && $event.preventDefault()">
        <form @submit.prevent="retry">
          <h2>确认重试未完成记录</h2>
          <p>{{ batch.source }} → {{ batch.destination || batch.output }} · {{ batch.level }}</p>
          <p>原查询结果第 {{ entries }} 条，共 {{ transfer.retryRows.length }} 条。</p>
          <p class="feedback warning">按整条记录重新获取，可能重复发送已传输的影像。C-GET 会替换同路径文件。</p>
          <label v-for="(node, i) in required" :key="node.name">输入生产节点名 {{ node.name }} 确认
            <input v-model="confirmed[i]" required autocomplete="off">
          </label>
          <p v-if="error" role="alert" class="feedback failure">{{ error }}</p>
          <div class="actions">
            <button class="primary" :disabled="busy || required.some((n, i) => confirmed[i] !== n.name)">确认重试</button>
            <button type="button" :disabled="busy" @click="retryDialog.close()">取消</button>
          </div>
        </form>
      </dialog>
    </template>
  </div>
</template>

<style scoped>
.live { padding: 14px; background: #f1f6fc; border-radius: 8px; margin-top: 10px; }
progress { display: block; width: 100%; accent-color: var(--blue); margin-top: 8px; }
dialog { width: min(520px, 95vw); border: 0; border-radius: 10px; color: inherit; overflow-wrap: anywhere; }
dialog::backdrop { background: #112f5080; }
</style>
