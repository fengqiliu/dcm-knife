<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { request } from './api.js'
import WorklistEditor from './WorklistEditor.vue'

const props = defineProps({ kind: String, title: String })
const storage = props.kind === 'store'
const base = '/api/scp/' + props.kind
const form = reactive({ aet: storage ? 'MYPACS' : 'MYRIS', port: storage ? 11112 : 11113, path: '' })
const state = ref(null)
const busy = ref(false)
const problem = ref(null)
const offline = ref(false)
const page = ref(0)
const filesOnly = ref(false)
const labels = { scp_started: '已启动', scp_stopped: '已停止', association: '关联', file_stored: '已接收', store_failed: '接收失败', mwl_query: '查询' }
const events = computed(() => {
  const all = state.value?.events || []
  return filesOnly.value ? all.filter(e => e.event === 'file_stored') : all
})
const visible = computed(() => events.value.slice(page.value * 10, page.value * 10 + 10))
let timer
let disposed = false
let version = 0

async function update(action) {
  clearTimeout(timer)
  const current = ++version
  if (action) {
    busy.value = true
    problem.value = null
  }
  try {
    const result = action
      ? await request(base + '/' + action, 'POST', action === 'start' ? form : {})
      : await request(base)
    if (current !== version) return
    if (!state.value || result.running) {
      form.path = result.path
      if (result.summary) Object.assign(form, { aet: result.summary.aet, port: result.summary.port })
    }
    if (offline) problem.value = null
    offline.value = false
    state.value = result
    if (action || page.value * 10 >= events.value.length) page.value = 0
  } catch (error) {
    if (current !== version) return
    problem.value = error
    offline.value = !action
  } finally {
    if (!disposed && current === version) {
      busy.value = false
      timer = setTimeout(() => update(), 1000)
    }
  }
}

onMounted(() => update())
onBeforeUnmount(() => {
  disposed = true
  clearTimeout(timer)
})
</script>

<template>
  <section class="sheet">
    <div class="panel-heading">
      <h2>{{ title }}</h2>
      <strong>{{ offline ? '连接中断' : !state ? '读取中' : state.running ? '运行中' : '已停止' }}</strong>
    </div>
    <form v-if="state" class="form-grid" @submit.prevent="update(state.running ? 'stop' : 'start')">
      <fieldset :disabled="busy || state.running || offline">
        <label>AE Title<input v-model.trim="form.aet" maxlength="16" required></label>
        <label>监听端口<input v-model.number="form.port" type="number" min="0" max="65535" required></label>
        <label>{{ storage ? '接收目录' : '工作列表文件（JSON / CSV）' }}
          <input v-model="form.path" required placeholder="服务端绝对路径">
        </label>
      </fieldset>
      <small class="muted">{{ storage ? '同一路径下的重复实例会替换旧文件，请使用独立测试目录。' : '可用 dcmknife scp mwl --init-sample 生成示例。文件修改后，下次查询自动加载。' }}</small>
      <button :class="state.running ? 'danger' : 'primary'" :disabled="busy || offline">
        {{ busy ? '处理中…' : state.running ? '停止服务' : '启动服务' }}
      </button>
    </form>
    <WorklistEditor v-if="!storage && state" :path="form.path" />
    <p v-if="problem" class="feedback failure" role="alert">{{ problem.message }}<small>{{ problem.hint }}</small></p>
    <div v-if="state?.summary" class="panel-body">
      <strong>{{ state.summary.aet }}@127.0.0.1:{{ state.summary.port }}</strong>
      <p>关联 {{ state.summary.associations }} 次
        <span v-if="storage"> · 接收 {{ state.summary.filesStored }} 个 · 失败 {{ state.summary.failures }} 个</span>
      </p>
      <div class="actions">
        <small>最近 100 条事件</small>
        <button v-if="storage" @click="filesOnly = !filesOnly; page = 0">{{ filesOnly ? '全部事件' : '只看接收文件' }}</button>
      </div>
      <p v-if="!events.length">暂无记录</p>
      <p v-for="(item, i) in visible" :key="i">
        <time>{{ new Date(item.time).toLocaleTimeString() }}</time>
        <b>{{ labels[item.event] || item.event }}</b> {{ item.detail }}
      </p>
      <div v-if="events.length > 10" class="actions">
        <button :disabled="!page" @click="page--">上一页</button>
        {{ page + 1 }} / {{ Math.ceil(events.length / 10) }}
        <button :disabled="(page + 1) * 10 >= events.length" @click="page++">下一页</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.panel-body { border-top: 1px solid var(--line); overflow-wrap: anywhere; font-size: 14px; }
time { font-variant-numeric: tabular-nums; margin-right: 8px; }
fieldset { min-width: 0; }
</style>
