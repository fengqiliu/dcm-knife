<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { request } from './api.js'
import FilePicker from './FilePicker.vue'
import Hl7MessageView from './Hl7MessageView.vue'
import TaskView from './TaskView.vue'

const inputs = ref([])
const shown = ref('')
const messages = ref([])
const page = ref(0)
const reading = ref(false)
const readProblem = ref(null)
const nodes = ref([])
const target = ref('')
const confirmNode = ref('')
const confirmName = ref('')
const busy = ref(false)
const problem = ref(null)
const taskId = ref('')
const tasks = ref([])
const states = { RUNNING: '运行中', SUCCEEDED: '已完成', FAILED: '失败', STOPPED: '已停止' }
const current = computed(() => messages.value[page.value])
const fileName = path => String(path || '').split(/[\\/]/).pop()
let version = 0

// 选择改变时显示最后选中的文件
watch(inputs, list => { if (!list.includes(shown.value)) shown.value = list.at(-1) || '' })
watch(shown, async path => {
  const ticket = ++version
  messages.value = []
  page.value = 0
  readProblem.value = null
  reading.value = !!path
  if (!path) return
  try {
    const result = await request('/api/hl7/inspect', 'POST', { path })
    if (ticket === version) messages.value = result.messages
  } catch (error) {
    if (ticket === version) readProblem.value = error
  } finally {
    if (ticket === version) reading.value = false
  }
})
watch([inputs, target], () => {
  cancel()
  problem.value = null
})

function cancel() {
  confirmNode.value = ''
  confirmName.value = ''
}

async function send(confirmProduction) {
  if (busy.value) return
  busy.value = true
  problem.value = null
  try {
    const task = await request('/api/tasks/hl7', 'POST', { target: target.value, inputs: inputs.value, confirmProduction })
    taskId.value = task.id
    cancel()
    await refresh()
  } catch (error) {
    if (error.code === 'CONFIRMATION_REQUIRED' && error.confirmationNode) {
      confirmName.value = ''
      confirmNode.value = error.confirmationNode
    } else {
      problem.value = error
    }
  } finally {
    busy.value = false
  }
}

async function refresh() {
  tasks.value = (await request('/api/tasks')).filter(t => t.kind === 'hl7')
  if (!taskId.value) taskId.value = tasks.value[0]?.id || ''
}

onMounted(async () => {
  try {
    nodes.value = await request('/api/nodes')
    await refresh()
  } catch (error) {
    problem.value = error
  }
})
</script>

<template>
  <main class="files-main">
    <div class="heading">
      <div>
        <h1>HL7</h1>
        <p>查看 HL7 v2 消息的字段和编码，用 MLLP 发送到 HIS、RIS 或集成平台的接口并解释应答。</p>
      </div>
      <a class="switch-page" href="#/scp">模拟接收消息 →</a>
    </div>
    <div class="workbench">
      <div class="picker" :inert="busy"><FilePicker v-model="inputs" multiple files-only no-upload /></div>
      <div class="stack">
        <section class="sheet">
          <div class="panel-heading"><h2>发送设置</h2><span class="tag">MLLP 明文</span></div>
          <form class="panel-body form-grid" @submit.prevent="send()">
            <label>对方 HL7 接口
              <input v-model.trim="target" list="hl7-targets" :disabled="busy" required placeholder="主机:端口，或已保存的节点名">
              <datalist id="hl7-targets">
                <option v-for="n in nodes" :key="n.name" :value="n.name">{{ n.host }}:{{ n.port }}{{ n.production ? ' · 生产' : '' }}</option>
              </datalist>
              <small class="muted">HL7 端口通常与 DICOM 端口不同，常见为 2575。选用节点名时，按该节点保存的端口发送。</small>
            </label>
            <button class="primary" :disabled="busy || !!confirmNode || !inputs.length || !target">发送 HL7 消息（{{ inputs.length }} 个文件）</button>
          </form>
          <div v-if="confirmNode" class="panel-body confirm" role="dialog" aria-label="确认向生产主机发送 HL7 消息">
            <p>目标 {{ target }} 所在主机是生产节点 <strong>{{ confirmNode }}</strong>，消息可能改变登记、申请或报告。请核对所选的 {{ inputs.length }} 个文件，输入生产节点名确认：</p>
            <input v-model="confirmName" aria-label="输入节点名确认" :placeholder="confirmNode">
            <div class="actions">
              <button class="danger" type="button" :disabled="busy || confirmName !== confirmNode" @click="send(confirmName)">确认发送</button>
              <button type="button" :disabled="busy" @click="cancel">取消</button>
            </div>
          </div>
          <p v-if="problem" class="feedback failure" role="alert">{{ problem.message }}<small v-if="problem.hint">{{ problem.hint }}</small></p>
        </section>
        <TaskView v-if="taskId" :key="taskId" :task-id="taskId" :busy="busy" @finished="refresh" />
        <section class="sheet">
          <div class="panel-heading">
            <h2>消息内容</h2>
            <span v-if="messages.length > 1" class="pager">
              <button type="button" :disabled="!page" @click="page--">上一条</button>
              {{ page + 1 }} / {{ messages.length }}
              <button type="button" :disabled="page + 1 >= messages.length" @click="page++">下一条</button>
            </span>
          </div>
          <div class="panel-body">
            <label v-if="inputs.length > 1">显示文件
              <select v-model="shown"><option v-for="p in inputs" :key="p" :value="p">{{ fileName(p) }}</option></select>
            </label>
            <p v-if="!shown">在左侧勾选 HL7 消息文件，这里显示它的内容。</p>
            <p v-else-if="reading">正在读取…</p>
            <p v-else-if="readProblem" class="feedback failure" role="alert">{{ readProblem.message }}<small v-if="readProblem.hint">{{ readProblem.hint }}</small></p>
            <Hl7MessageView v-else-if="current" :key="shown + page" :message="current" />
          </div>
        </section>
        <section v-if="tasks.length" class="sheet">
          <div class="panel-heading"><h2>本次运行的 HL7 发送任务</h2></div>
          <ul class="history">
            <li v-for="t in tasks" :key="t.id">
              <button type="button" :class="{ active: t.id === taskId }" @click="taskId = t.id">
                {{ t.title }} <span class="muted">{{ new Date(t.startedAt).toLocaleTimeString() }} · {{ states[t.state] }} · {{ t.done }} / {{ t.total }}</span>
              </button>
            </li>
          </ul>
        </section>
      </div>
    </div>
  </main>
</template>

<style scoped>
.switch-page { color: var(--blue); white-space: nowrap; font-size: 14px; }
.picker { min-width: 0; }
.picker :deep(.entries button) { white-space: normal; overflow-wrap: anywhere; font-size: 14px; }
.picker :deep(.path-row input) { max-width: none; }
.pager { display: flex; align-items: center; gap: 8px; font-size: 14px; }
.history button { font-size: 14px; white-space: normal; overflow-wrap: anywhere; }
label small { display: block; font-weight: normal; margin-top: 4px; }
@media (max-width: 620px) { .heading { flex-wrap: wrap; gap: 8px; } }
</style>
