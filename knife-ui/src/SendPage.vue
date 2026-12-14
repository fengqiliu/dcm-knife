<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { request } from './api.js'
import FilePicker from './FilePicker.vue'
import TaskView from './TaskView.vue'

// 发送、存储承诺、MPPS 三个路由共用文件选择和目标节点，但任务与生产确认各自独立。
const props = defineProps({ mode: { type: String, default: 'store' } })
const kind = computed(() => props.mode)
const commit = computed(() => props.mode === 'commit')
const mpps = computed(() => props.mode === 'mpps')
const MPPS_STATUSES = [
  { value: 'COMPLETED', label: '已完成（COMPLETED）' },
  { value: 'DISCONTINUED', label: '已中止（DISCONTINUED）' },
  { value: 'IN PROGRESS', label: '进行中（只发 N-CREATE）' },
]
const PAGES = {
  store: { title: '发送', history: '发送' },
  commit: { title: '存储承诺', history: '存储承诺' },
  mpps: { title: 'MPPS 上报', history: 'MPPS' },
}
const page = computed(() => PAGES[props.mode])
const ENDPOINTS = { store: '/api/tasks/store', commit: '/api/tasks/commit', mpps: '/api/tasks/mpps' }
const inputs = ref([])
const nodes = ref([])
const nodeName = ref('')
const parallel = ref(1)
const reportTimeout = ref(60)
const mppsStatus = ref('COMPLETED')
const listenPort = ref('')
const confirmName = ref('')
const confirming = ref(false)
const busy = ref(false)
const problem = ref(null)
const selected = ref({ store: '', commit: '', mpps: '' })
const taskId = computed(() => selected.value[kind.value])
const tasks = ref([])
const history = computed(() => tasks.value.filter(t => t.kind === kind.value))
const states = { RUNNING: '运行中', SUCCEEDED: '已完成', FAILED: '失败', STOPPED: '已停止' }

function historySummary(task) {
  const state = states[task.state]
  if (task.kind === 'mpps') return state + (task.result ? ' · ' + task.result.instances + ' 个实例' : '')
  if (task.kind !== 'commit') return state + ' · ' + task.done + (task.total ? ' / ' + task.total : '')
  if (task.done) return '成功 ' + (task.done - task.failed) + ' · 失败 ' + task.failed
  if (task.state === 'RUNNING' && task.total) return '等待回报 · ' + task.total + ' 个实例'
  return state
}

const node = computed(() => nodes.value.find(n => n.name === nodeName.value))

async function refresh() {
  tasks.value = await request('/api/tasks')
  for (const k of ['commit', 'mpps']) {
    if (!selected.value[k]) selected.value[k] = tasks.value.find(t => t.kind === k)?.id || ''
  }
}

// 待确认的请求：target 是实际要发往的节点（继续发送时是原任务的节点，与下拉框无关）
const pending = ref(null)

function begin() {
  if (commit.value) {
    const body = { node: nodeName.value, inputs: [...inputs.value], reportTimeout: reportTimeout.value }
    if (listenPort.value !== '' && listenPort.value !== null) body.listenPort = Number(listenPort.value)
    return start(body)
  }
  if (mpps.value) {
    return start({ node: nodeName.value, inputs: [...inputs.value], status: mppsStatus.value })
  }
  return submit({ node: nodeName.value, inputs: inputs.value, parallel: parallel.value }, node.value)
}

function resume(summary) {
  // 继续发送只能发往原任务的节点；后端也会拒绝改发到其他节点
  return submit({ resumeJobId: summary.jobId, parallel: parallel.value }, summary.node)
}

function submit(body, target) {
  problem.value = null
  if (target?.production) {
    confirmName.value = ''
    pending.value = { body, target }
    confirming.value = true
    return
  }
  return start(body)
}

function confirm() {
  const { body } = pending.value
  return start({ ...body, confirmProduction: confirmName.value })
}

function cancel() {
  confirming.value = false
  pending.value = null
  confirmName.value = ''
}

watch([kind, nodeName, inputs, reportTimeout, listenPort, mppsStatus], () => {
  cancel()
  problem.value = null
})

async function start(body) {
  if (busy.value) return
  const operation = kind.value
  busy.value = true
  problem.value = null
  try {
    const endpoint = ENDPOINTS[operation]
    const task = await request(endpoint, 'POST', body)
    selected.value[operation] = task.id
    cancel()
    await refresh()
  } catch (error) {
    if (operation !== kind.value) return
    if (operation !== 'store' && error.code === 'CONFIRMATION_REQUIRED' && error.confirmationNode) {
      pending.value = { body, target: { name: error.confirmationNode } }
      confirmName.value = ''
      confirming.value = true
      return
    }
    problem.value = error
    if (error.code === 'CONFIRMATION_REQUIRED') nodes.value = await request('/api/nodes')
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  try {
    nodes.value = await request('/api/nodes')
    if (nodes.value.length) nodeName.value = nodes.value[0].name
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
        <h1>{{ page.title }}</h1>
        <p v-if="mpps">选择同一检查的 DICOM 文件或目录，模拟设备向 RIS 上报 MPPS。只读文件头，不发送或修改影像。</p>
        <p v-else-if="commit">选择已发送的 DICOM 文件或目录，向 PACS 核对归档结果。只发送实例引用，不重传或删除影像。</p>
        <p v-else>选择文件或目录，用 C‑STORE 发送到已保存的节点。逐文件显示结果，可中途停止并继续。</p>
      </div>
      <a v-if="mode !== 'store'" class="switch-page" href="#/send">← 返回发送</a>
      <span v-else class="switch-page"><a href="#/commit">请求存储承诺 →</a><a href="#/mpps">上报 MPPS →</a></span>
    </div>
    <div class="workbench">
      <div class="picker" :inert="busy"><FilePicker v-model="inputs" multiple /></div>
      <div class="stack">
        <section class="sheet">
          <div class="panel-heading">
            <h2>{{ commit ? '承诺请求' : mpps ? 'MPPS 设置' : '发送设置' }}</h2>
            <span v-if="commit" class="tag">{{ listenPort ? '原关联或回连端口' : '原关联回报' }}</span>
            <span v-else-if="mpps" class="tag">同一关联 N-CREATE + N-SET</span>
          </div>
          <form class="panel-body form-grid" :class="{ 'commit-form': mode !== 'store', 'mpps-form': mpps }" @submit.prevent="begin">
            <label>目标节点
              <select v-model="nodeName" :disabled="busy" required>
                <option v-if="!nodes.length" value="">暂无可用节点</option>
                <option v-for="n in nodes" :key="n.name" :value="n.name">{{ n.name }}（{{ n.aet }}@{{ n.host }}:{{ n.port }}）{{ n.production ? ' · 生产' : '' }}</option>
              </select>
            </label>
            <label v-if="commit">回报超时（秒）<input v-model.number="reportTimeout" :disabled="busy" type="number" min="1" max="86400" required></label>
            <label v-if="commit" class="wide">回连端口（可选）<input v-model="listenPort" :disabled="busy" type="number" min="0" max="65535" placeholder="留空按设置 commitListenPort；0 只等原关联">
              <small class="muted">PACS 另开关联回报时，需在 PACS 中登记本机 AE、IP 和此端口，并在防火墙放行。</small></label>
            <label v-else-if="mpps">最终状态
              <select v-model="mppsStatus" :disabled="busy">
                <option v-for="s in MPPS_STATUSES" :key="s.value" :value="s.value">{{ s.label }}</option>
              </select>
            </label>
            <label v-else>并发关联数<input v-model.number="parallel" type="number" min="1" max="8" required></label>
            <p v-if="!nodes.length" class="muted">还没有节点，请先在<a href="#/nodes">节点管理</a>中添加。</p>
            <p v-if="node?.production" class="feedback warning">目标是生产节点，本次操作需要单独输入节点名确认。</p>
            <button class="primary" :disabled="busy || confirming || !inputs.length || !nodeName">{{ commit ? '请求存储承诺' : mpps ? '上报 MPPS' : '开始发送' }}（{{ inputs.length }} 项）</button>
          </form>
          <div v-if="confirming && pending" class="panel-body confirm" role="dialog" :aria-label="commit ? '确认生产节点存储承诺' : mpps ? '确认向生产节点上报 MPPS' : '确认发送到生产节点'">
            <p v-if="mpps">目标 {{ pending.body.node }}（{{ node?.aet }}@{{ node?.host }}:{{ node?.port }}）使用生产节点地址，上报会改变 RIS 中的检查状态。请核对所选的 {{ pending.body.inputs.length }} 个路径，输入生产节点名 <strong>{{ pending.target.name }}</strong> 确认上报。</p>
            <p v-else-if="commit">目标 {{ pending.body.node }}（{{ node?.aet }}@{{ node?.host }}:{{ node?.port }}）使用生产节点地址。请核对所选的 {{ pending.body.inputs.length }} 个路径，输入生产节点名 <strong>{{ pending.target.name }}</strong> 确认请求。</p>
            <p v-else>即将向生产节点 <strong>{{ pending.target.name }}</strong>
              {{ pending.body.resumeJobId ? '继续发送任务 ' + pending.body.resumeJobId : '发送 ' + pending.body.inputs.length + ' 个路径' }}。请输入节点名确认：</p>
            <input v-model="confirmName" aria-label="输入节点名确认" :placeholder="pending.target.name">
            <div class="actions">
              <button class="danger" type="button" :disabled="busy || confirmName !== pending.target.name" @click="confirm">{{ commit ? '确认请求存储承诺' : mpps ? '确认上报 MPPS' : '确认发送到生产节点' }}</button>
              <button type="button" :disabled="busy" @click="cancel">取消</button>
            </div>
          </div>
          <p v-if="problem" class="feedback failure" role="alert">{{ problem.message }}<small v-if="problem.hint">{{ problem.hint }}</small></p>
        </section>
        <TaskView v-if="taskId" :key="taskId" :task-id="taskId" :busy="busy" @resume="resume" @finished="refresh" />
        <section v-else-if="commit" class="sheet panel-body guide">
          <h2>如何判断承诺结果</h2>
          <p><strong>1　请求受理</strong>　N-ACTION 成功后开始计时。PACS 在原关联回报，或填写回连端口后另开关联回报。</p>
          <p><strong>2　核对回报</strong>　收到 N-EVENT-REPORT 后，逐个核对实例。超时或停止时，请用交易 UID 向 PACS 核查。</p>
        </section>
        <section v-else-if="mpps" class="sheet panel-body guide">
          <h2>上报内容</h2>
          <p><strong>N-CREATE</strong>　患者、检查和 Accession 取自第一个文件，状态 IN PROGRESS，执行设备为本机 AE。</p>
          <p><strong>N-SET</strong>　按序列列出全部实例，状态改为所选的 COMPLETED 或 DISCONTINUED。</p>
          <p>所有文件须属于同一检查和同一患者。RIS 拒绝时页面显示状态码、对方说明和 MPPS UID。</p>
        </section>
        <section v-if="history.length" class="sheet">
          <div class="panel-heading"><h2>本次运行的{{ page.history }}任务</h2></div>
          <ul class="history">
            <li v-for="t in history" :key="t.id">
              <button type="button" :class="{ active: t.id === taskId }" @click="selected[kind] = t.id">
                {{ t.title }} <span class="muted">{{ new Date(t.startedAt).toLocaleTimeString() }} · {{ historySummary(t) }}</span>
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
.switch-page a + a { margin-left: 16px; }
.picker { min-width: 0; }
.picker :deep(.entries button) { white-space: normal; overflow-wrap: anywhere; font-size: 14px; }
.picker :deep(.path-row input) { max-width: none; }
.commit-form { grid-template-columns: minmax(0, 1fr) 160px; }
.commit-form > :is(p, button) { grid-column: 1 / -1; }
.commit-form button { margin-top: 4px; }
.mpps-form { grid-template-columns: minmax(0, 1fr) 220px; }
.commit-form > .wide { grid-column: 1 / -1; }
.commit-form small { display: block; font-weight: normal; margin-top: 4px; }
.guide p, .history button { font-size: 14px; white-space: normal; overflow-wrap: anywhere; }
.guide strong { color: var(--blue); }
@media (max-width: 620px) {
  .heading { flex-wrap: wrap; gap: 8px; }
  .commit-form, .mpps-form { grid-template-columns: minmax(0, 1fr); }
}
</style>
