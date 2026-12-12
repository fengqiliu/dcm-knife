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

function begin() {
  problem.value = null
  if (node.value?.production) {
    confirmName.value = ''
    confirming.value = true
    return
  }
  return start({})
}

async function start(extra) {
  busy.value = true
  problem.value = null
  try {
    const body = { node: nodeName.value, inputs: inputs.value, parallel: parallel.value, ...extra }
    if (node.value?.production) body.confirmProduction = confirmName.value
    const task = await request('/api/tasks/store', 'POST', body)
    taskId.value = task.id
    confirming.value = false
    await refresh()
  } catch (error) {
    problem.value = error
  } finally {
    busy.value = false
  }
}

function resume(jobId) {
  if (node.value?.production) {
    problem.value = { message: '继续发送到生产节点同样需要确认，请在下方输入节点名后点击继续', hint: '' }
    confirmName.value = ''
    confirming.value = true
    pendingResume.value = jobId
    return
  }
  return start({ resumeJobId: jobId, inputs: [] })
}

const pendingResume = ref('')

function confirm() {
  const extra = pendingResume.value ? { resumeJobId: pendingResume.value, inputs: [] } : {}
  pendingResume.value = ''
  return start(extra)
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
          <div v-if="confirming" class="panel-body confirm" role="dialog" aria-label="确认发送到生产节点">
            <p>即将向生产节点 <strong>{{ node.name }}</strong> {{ pendingResume ? '继续发送任务 ' + pendingResume : '发送 ' + inputs.length + ' 个路径' }}。请输入节点名确认：</p>
            <input v-model="confirmName" aria-label="输入节点名确认" :placeholder="node.name">
            <div class="actions">
              <button class="danger" type="button" :disabled="busy || confirmName !== node.name" @click="confirm">确认发送到生产节点</button>
              <button type="button" :disabled="busy" @click="confirming = false; pendingResume = ''">取消</button>
            </div>
          </div>
          <p v-if="problem" class="feedback failure" role="alert">{{ problem.message }}<small v-if="problem.hint">{{ problem.hint }}</small></p>
        </section>
        <TaskView v-if="taskId" :task-id="taskId" @resume="resume" @finished="refresh" />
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
