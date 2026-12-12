<script setup>
import { computed, onMounted, ref } from 'vue'
import { request } from './api.js'
import FilePicker from './FilePicker.vue'
import TaskView from './TaskView.vue'

const inputs = ref([])
const nodes = ref([])
const nodeName = ref('')
const parallel = ref(1)
const confirmName = ref('')
const confirming = ref(false)
const busy = ref(false)
const problem = ref(null)
const taskId = ref('')
const history = ref([])

const node = computed(() => nodes.value.find(n => n.name === nodeName.value))

async function refresh() {
  history.value = (await request('/api/tasks')).filter(t => t.kind === 'store')
}

// 待确认的请求：target 是实际要发往的节点（继续发送时是原任务的节点，与下拉框无关）
const pending = ref(null)

function begin() {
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
}

async function start(body) {
  if (busy.value) return
  busy.value = true
  problem.value = null
  try {
    const task = await request('/api/tasks/store', 'POST', body)
    taskId.value = task.id
    confirming.value = false
    pending.value = null
    await refresh()
  } catch (error) {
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
        <h1>发送</h1>
        <p>选择文件或目录，用 C‑STORE 发送到已保存的节点。逐文件显示结果，可中途停止并继续。</p>
      </div>
    </div>
    <div class="workbench">
      <FilePicker v-model="inputs" multiple />
      <div class="stack">
        <section class="sheet">
          <div class="panel-heading"><h2>发送设置</h2></div>
          <form class="panel-body form-grid" @submit.prevent="begin">
            <label>目标节点
              <select v-model="nodeName" required>
                <option v-for="n in nodes" :key="n.name" :value="n.name">{{ n.name }}（{{ n.aet }}@{{ n.host }}:{{ n.port }}）{{ n.production ? ' · 生产' : '' }}</option>
              </select>
            </label>
            <label>并发关联数<input v-model.number="parallel" type="number" min="1" max="8" required></label>
            <p v-if="!nodes.length" class="muted">还没有节点，请先在“节点管理”中添加。</p>
            <p v-if="node?.production" class="feedback warning">目标是生产节点，发送前需要输入节点名确认。</p>
            <button class="primary" :disabled="busy || !inputs.length || !nodeName">开始发送（{{ inputs.length }} 项）</button>
          </form>
          <div v-if="confirming && pending" class="panel-body confirm" role="dialog" aria-label="确认发送到生产节点">
            <p>即将向生产节点 <strong>{{ pending.target.name }}</strong>
              {{ pending.body.resumeJobId ? '继续发送任务 ' + pending.body.resumeJobId : '发送 ' + pending.body.inputs.length + ' 个路径' }}。请输入节点名确认：</p>
            <input v-model="confirmName" aria-label="输入节点名确认" :placeholder="pending.target.name">
            <div class="actions">
              <button class="danger" type="button" :disabled="busy || confirmName !== pending.target.name" @click="confirm">确认发送到生产节点</button>
              <button type="button" :disabled="busy" @click="cancel">取消</button>
            </div>
          </div>
          <p v-if="problem" class="feedback failure" role="alert">{{ problem.message }}<small v-if="problem.hint">{{ problem.hint }}</small></p>
        </section>
        <TaskView v-if="taskId" :task-id="taskId" :busy="busy" @resume="resume" @finished="refresh" />
        <section v-if="history.length" class="sheet">
          <div class="panel-heading"><h2>本次运行的发送任务</h2></div>
          <ul class="history">
            <li v-for="t in history" :key="t.id">
              <button type="button" :class="{ active: t.id === taskId }" @click="taskId = t.id">
                {{ t.title }} <span class="muted">{{ t.done }}{{ t.total ? ' / ' + t.total : '' }} · {{ t.state }}</span>
              </button>
            </li>
          </ul>
        </section>
      </div>
    </div>
  </main>
</template>
