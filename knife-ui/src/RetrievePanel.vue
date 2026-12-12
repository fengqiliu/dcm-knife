<script setup>
import { computed, onMounted, ref } from 'vue'
import { request } from './api.js'
import TaskView from './TaskView.vue'
import FilePicker from './FilePicker.vue'

const emit = defineEmits(['submitted'])
const props = defineProps({ entry: Object, nodes: Array, levels: Object })
const method = ref('move')
const isGet = computed(() => method.value === 'get')
const outputDir = ref('')
const extra = ref('')
const folder = ref(null)
const optionsError = ref('')
const dest = ref('')
const dialog = ref(null)
const confirmNames = ref([])
const busy = ref(false)
const problem = ref('')
const history = ref([])
const taskId = ref('')
const required = computed(() => isGet.value ? [] : props.nodes.filter(node => node.production &&
  (node.name === props.entry?.query.node || node.aet.trim().toUpperCase() === dest.value.toUpperCase())))
const approved = computed(() => required.value.every((node, i) => confirmNames.value[i] === node.name))
const key = { PATIENT: 'PatientID', STUDY: 'StudyInstanceUID', SERIES: 'SeriesInstanceUID', IMAGE: 'SOPInstanceUID' }

async function refresh() {
  try {
    history.value = (await request('/api/tasks')).filter(item => ['move', 'get'].includes(item.kind))
    if (!taskId.value && history.value.length) taskId.value = history.value[0].id
  } catch (e) {
    problem.value = e.message
  }
}

function review() {
  problem.value = ''
  confirmNames.value = []
  dialog.value.showModal()
}

async function submit() {
  if (!approved.value || busy.value) return
  busy.value = true
  problem.value = ''
  try {
    const options = isGet.value
      ? { outputDir: outputDir.value, extraSopClasses: extra.value.split(/[,\s]+/).filter(Boolean) }
      : { destinationAet: dest.value, confirmations: confirmNames.value }
    const task = await request(isGet.value ? '/api/query/get' : '/api/query/move', 'POST', {
      queryId: props.entry.result.queryId, rows: [...props.entry.selected],
      ...options,
    })
    taskId.value = task.id
    emit('submitted', props.entry.result.queryId)
    dialog.value.close()
    await refresh()
  } catch (error) {
    problem.value = error.message
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  refresh()
  try {
    const defaults = await request('/api/query/get-defaults')
    if (!outputDir.value) outputDir.value = defaults.outputDir
  } catch (error) {
    optionsError.value = error.message
  }
})
</script>

<template>
  <section v-if="entry?.result.queryId" class="sheet">
    <div class="panel-heading">
      <h2>影像获取</h2>
      <div class="actions">
        <button v-for="mode in ['move', 'get']" :key="mode" :class="{ primary: method === mode }"
          :aria-pressed="method === mode" @click="method = mode">
          {{ mode === 'get' ? 'C-GET · 收到服务端' : 'C-MOVE · 发往 AE' }}
        </button>
      </div>
      <span>已选 {{ entry.selected.length }} / 50 条</span>
    </div>
    <form @submit.prevent="review">
      <div class="destination">
        <template v-if="isGet">
          <label>服务端收图目录<input v-model.trim="outputDir" placeholder="服务端绝对路径" required></label>
          <button type="button" @click="folder.showModal()">选择目录</button>
          <label>附加 Storage SOP 类 UID（可选）
            <input v-model.trim="extra" placeholder="多个 UID 用空格或逗号分隔">
          </label>
        </template>
        <label v-else>从已保存节点选取 AE
          <select :value="''" @change="dest = $event.target.value; $event.target.value = ''">
            <option value="" disabled>选择节点或手动输入</option>
            <option v-for="n in nodes" :key="n.name" :value="n.aet">{{ n.name }} · {{ n.aet }}{{ n.production ? ' · 生产' : '' }}</option>
          </select>
        </label>
        <label v-if="!isGet">目标 AE Title
          <input v-model.trim="dest" required maxlength="16" placeholder="接收端 AE">
        </label>
        <button class="primary" :disabled="busy || (isGet ? !outputDir : !dest) || !entry.selected.length || entry.selected.length > 50">核对并获取</button>
      </div>
      <small v-if="isGet">通过当前关联接收，无需配置目标 AE。文件写入运行 dcm-knife 的机器，同路径重复实例会替换旧文件。</small>
      <small v-if="isGet && optionsError">{{ optionsError }}</small>
      <small v-if="!isGet">源 PACS 依据自身配置将影像发送到目标 AE。这里只提交 AE Title，请先在源 PACS 核对接收地址、端口及权限。</small>
    </form>
    <dialog ref="folder" aria-label="选择收图目录">
      <div class="panel-heading"><h2>选择收图目录</h2><button @click="folder.close()">关闭</button></div>
      <FilePicker v-if="isGet" directory-only @choose="path => { outputDir = path; folder.close() }" />
    </dialog>
    <dialog ref="dialog" :aria-label="isGet ? '确认 C-GET' : '确认 C-MOVE'" @cancel="busy && $event.preventDefault()">
      <form @submit.prevent="submit">
        <h2>{{ isGet ? '确认 C-GET' : '确认 C-MOVE' }}</h2>
        <p v-if="isGet">源节点 {{ entry.query.node }} → 服务端目录 <strong>{{ outputDir }}</strong></p>
        <p v-if="isGet" class="feedback warning">同路径重复实例将被替换，请核对保存目录。</p>
        <p v-else>源节点 {{ entry.query.node }} → 目标 AE <strong>{{ dest }}</strong></p>
        <p>{{ levels[entry.query.level] }}级 · {{ entry.selected.length }} 条。将获取所选范围内的全部影像。</p>
        <ol>
          <li v-for="i in entry.selected" :key="i">{{ entry.result.matches[i][key[entry.query.level]] || '缺少唯一标识' }}</li>
        </ol>
        <label v-for="(node, i) in required" :key="node.name">
          {{ node.name === entry.query.node ? '源' : '目标' }}节点为生产节点，请输入 {{ node.name }} 确认
          <input v-model="confirmNames[i]" autocomplete="off" required>
        </label>
        <p v-if="problem" class="feedback failure" role="alert">{{ problem }}</p>
        <div class="actions">
          <button class="primary" :disabled="!approved || busy">{{ isGet ? '确认发起 C-GET' : '确认发起 C-MOVE' }}</button>
          <button type="button" :disabled="busy" @click="dialog.close()">取消</button>
        </div>
      </form>
    </dialog>
  </section>
  <section v-if="history.length" class="sheet">
    <div class="panel-heading">
      <h2>本次运行的获取任务</h2>
      <select v-model="taskId" aria-label="选择获取任务">
        <option v-for="item in history" :key="item.id" :value="item.id">{{ new Date(item.startedAt).toLocaleTimeString() }} · {{ item.title }} · {{ item.state }}</option>
      </select>
    </div>
  </section>
  <TaskView v-if="taskId" :key="taskId" :task-id="taskId" @finished="refresh" @select="id => { taskId = id; refresh() }" />
</template>

<style scoped>
.destination { display: flex; align-items: end; gap: 12px; flex-wrap: wrap; }
label { flex: 1 1 220px; min-width: 0; }
small { color: var(--muted); }
dialog { overflow-wrap: anywhere; width: min(540px, 94vw); padding: 0; border: 0; border-radius: 12px; color: inherit; }
dialog::backdrop { background: #112f5080; }
ol { max-height: 180px; overflow: auto; overflow-wrap: anywhere; margin: 0; background: #f1f6fc; padding-block: 12px; }
.panel-heading { flex-wrap: wrap; }
.panel-heading select { max-width: 460px; }
</style>
