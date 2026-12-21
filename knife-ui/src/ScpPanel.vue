<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { request } from './api.js'
import WorklistEditor from './WorklistEditor.vue'

const props = defineProps({ kind: String, title: String })
const storage = props.kind === 'store'
const qr = props.kind === 'qr'
const mwl = props.kind === 'mwl'
const hl7 = props.kind === 'hl7'
const base = '/api/scp/' + props.kind
const defaults = { store: ['MYPACS', 11112], mwl: ['MYRIS', 11113], qr: ['MYQR', 11114], hl7: ['MYHIS', 2575] }[props.kind]
const form = reactive({ aet: defaults[0], port: defaults[1], path: '' })
// 存储承诺（Storage）与 MPPS（MWL）的设置，含义同 scp store --commit-* 和 scp mwl --no-mpps
const commit = reactive({
  enabled: true, reply: 'auto', replyTo: '', replyPort: null, failUids: '', failEvery: null, failReason: '0x0110',
  delaySeconds: 0
})
const mpps = ref(true)
// HL7 接收端的应答方式，含义同 scp hl7 --ack 和 --ack-delay
const answer = reactive({ ack: 'aa', ackDelay: 0 })
const state = ref(null)
const busy = ref(false)
const problem = ref(null)
const offline = ref(false)
const page = ref(0)
const filesOnly = ref(false)
const labels = {
  scp_started: '已启动', scp_stopped: '已停止', association: '关联', file_stored: '已接收', store_failed: '接收失败',
  mwl_query: '查询', qr_query: '查询', qr_retrieve: '获取', index_progress: '索引完成', error: '错误',
  commit_request: '承诺请求', commit_report: '承诺回报', mpps_received: 'MPPS',
  hl7_received: '消息', hl7_connection: '连接结束', warning: '提醒'
}
const replyModes = { same: '原关联', new: '新开关联' }
// 承诺记录：每个请求一行，按 Transaction UID 合并请求与回报（事件从新到旧）
const commitRecords = computed(() => {
  const rows = new Map()
  for (const e of [...(state.value?.events || [])].reverse()) {
    if (e.event !== 'commit_request' && e.event !== 'commit_report') continue
    const key = e.data?.transactionUid ?? e.time
    const row = rows.get(key) || { key, time: e.time }
    if (e.event === 'commit_request') Object.assign(row, { time: e.time, request: e.data })
    else row.report = e.data
    rows.set(key, row)
  }
  return [...rows.values()].reverse()
})
// MPPS 记录：每个实例一行，显示最近一次的状态、对照结果和问题
const mppsRecords = computed(() => {
  const rows = new Map()
  for (const e of [...(state.value?.events || [])].reverse()) {
    if (e.event !== 'mpps_received' || !e.data) continue
    const prev = rows.get(e.data.sopInstanceUid)
    const accepted = e.data.responseStatus === '0x0000'
    rows.set(e.data.sopInstanceUid, {
      uid: e.data.sopInstanceUid, time: e.time, callingAet: e.data.callingAet,
      status: accepted ? e.data.status : prev?.status ?? e.data.status,
      match: e.data.worklistMatch ?? prev?.match, findings: e.data.findings || [],
      rejected: accepted ? null : e.data.messageZh, history: [...(prev?.history || []), e.data]
    })
  }
  return [...rows.values()].reverse()
})
function startBody() {
  if (storage) {
    return {
      ...form,
      commit: {
        ...commit,
        replyTo: commit.replyTo.trim() || null,
        replyPort: commit.replyPort || null,
        failEvery: commit.failEvery || null,
        failUids: commit.failUids.split(/\s+/).filter(Boolean)
      }
    }
  }
  if (hl7) return { ...form, ack: answer.ack, ackDelay: answer.ackDelay || 0 }
  return mwl ? { ...form, mpps: mpps.value } : form
}
const index = computed(() => state.value?.index)
const indexing = computed(() => index.value && !index.value.done && !state.value?.error)
const listening = computed(() => state.value?.running && state.value?.summary)
const status = computed(() => {
  if (offline.value) return '连接中断'
  if (!state.value) return '读取中'
  if (qr && indexing.value) return '索引中'
  if (qr && state.value.running && !listening.value) return '准备中'
  return state.value.running ? '运行中' : '已停止'
})
const events = computed(() => {
  const all = state.value?.events || []
  return filesOnly.value ? all.filter(e => e.event === 'file_stored') : all
})
const hint = storage ? '同一路径下的重复实例会替换旧文件，请使用独立测试目录。'
  : qr ? '启动时增量索引该目录（data/index.db）；Storage 收到的文件会立即可查。C-MOVE 目标须在节点管理中登记，生产节点会被拒绝。'
  : hl7 ? '消息含患者信息，请使用独立目录并按要求保管。各种应答方式都会保存消息。'
  : '可用 dcmknife scp mwl --init-sample 生成示例。文件修改后，下次查询自动加载。'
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
    const body = action === 'start' ? startBody() : action === 'reindex' ? { path: form.path } : {}
    const result = action ? await request(base + '/' + action, 'POST', body) : await request(base)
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
      <strong>{{ status }}</strong>
    </div>
    <form v-if="state" class="form-grid" @submit.prevent="update(state.running ? 'stop' : 'start')">
      <fieldset :disabled="busy || state.running || offline">
        <label>{{ hl7 ? '本机应用名（来信没写接收应用时用于应答）' : 'AE Title' }}<input v-model.trim="form.aet" maxlength="16" required></label>
        <label>监听端口<input v-model.number="form.port" type="number" min="0" max="65535" required></label>
        <label>{{ storage ? '接收目录' : hl7 ? '保存目录' : qr ? '影像目录（建立索引，默认与 Storage 接收目录相同）' : '工作列表文件（JSON / CSV）' }}
          <input v-model="form.path" required placeholder="服务端绝对路径">
        </label>
        <label v-if="storage" class="check"><input v-model="commit.enabled" type="checkbox"> 存储承诺（Storage Commitment）</label>
        <details v-if="storage && commit.enabled" class="settings">
          <summary>存储承诺设置</summary>
          <label>回报方式
            <select v-model="commit.reply">
              <option value="auto">auto：原关联还在就用原关联，否则新开关联</option>
              <option value="same">same：只用原关联</option>
              <option value="new">new：总是新开关联</option>
            </select>
          </label>
          <label>回报目标（节点名或 AE@主机:端口，留空按对方 AE 查节点表）<input v-model.trim="commit.replyTo"></label>
          <label>回报端口（目标找不到时，发到请求方 IP 的此端口）
            <input v-model.number="commit.replyPort" type="number" min="1" max="65535">
          </label>
          <label>回报前等待（秒）<input v-model.number="commit.delaySeconds" type="number" min="0" max="300"></label>
          <label>故障模拟：这些实例回失败（每行一个 UID）<textarea v-model="commit.failUids" rows="2"></textarea></label>
          <label>故障模拟：每 N 个实例失败一个<input v-model.number="commit.failEvery" type="number" min="1"></label>
          <label>故障模拟的失败原因<input v-model.trim="commit.failReason" placeholder="0x0110"></label>
        </details>
        <label v-if="mwl" class="check"><input v-model="mpps" type="checkbox"> 接收 MPPS（保存到 data/mpps）</label>
        <label v-if="hl7">应答方式
          <select v-model="answer.ack">
            <option value="aa">AA：接受</option>
            <option value="ae">AE：处理出错</option>
            <option value="ar">AR：拒收</option>
            <option value="none">不应答</option>
          </select>
        </label>
        <label v-if="hl7">应答前等待（秒）<input v-model.number="answer.ackDelay" type="number" min="0" max="300"></label>
      </fieldset>
      <small v-if="storage && commit.enabled" class="muted">设备收到成功的存储承诺后可能删除本地影像，测试时请确认设备的自动删除设置。</small>
      <small class="muted">{{ hint }}</small>
      <div class="actions">
        <button :class="state.running ? 'danger' : 'primary'" :disabled="busy || offline">
          {{ busy ? '处理中…' : state.running ? '停止服务' : '启动服务' }}
        </button>
        <button v-if="qr" type="button" :disabled="busy || offline || state.running || indexing"
          @click="update('reindex')">重新索引</button>
      </div>
    </form>
    <WorklistEditor v-if="kind === 'mwl' && state" :path="form.path" />
    <p v-if="problem" class="feedback failure" role="alert">{{ problem.message }}<small>{{ problem.hint }}</small></p>
    <p v-if="state?.error" class="feedback failure" role="alert">{{ state.error }}</p>
    <div v-if="qr && index" class="panel-body">
      <progress v-if="indexing" aria-label="索引进度"></progress>
      <p>{{ indexing ? '索引中' : '索引' }}：扫描 {{ index.scanned }} 个文件 · 新增 {{ index.indexed }} · 未变 {{ index.unchanged }}
        <span v-if="index.done"> · 删除 {{ index.removed }} · 无法识别 {{ index.failed }} · 用时 {{ Math.round(index.elapsedMs / 1000) }} 秒</span>
      </p>
    </div>
    <div v-if="state?.summary" class="panel-body">
      <strong>{{ hl7 ? '' : state.summary.aet + '@' }}127.0.0.1:{{ state.summary.port }}</strong>
      <p v-if="hl7">连接 {{ state.summary.associations }} 次 · 消息 {{ state.summary.filesStored }} 条 · 失败 {{ state.summary.failures }} 个</p>
      <p v-else>关联 {{ state.summary.associations }} 次
        <span v-if="storage"> · 接收 {{ state.summary.filesStored }} 个 · 失败 {{ state.summary.failures }} 个</span>
      </p>
      <p v-if="state.summary.commitRequests != null">存储承诺请求 {{ state.summary.commitRequests }} 个 · 回报失败
        {{ state.summary.commitReportsFailed }} 个</p>
      <p v-if="state.summary.mppsCreated != null">MPPS 创建 {{ state.summary.mppsCreated }} 条 · 更新
        {{ state.summary.mppsSet }} 次 · 拒绝 {{ state.summary.mppsRejected }} 次</p>
      <details v-if="commitRecords.length" open class="records">
        <summary>承诺记录（{{ commitRecords.length }}）</summary>
        <details v-for="row in commitRecords" :key="row.key">
          <summary>
            <time>{{ new Date(row.time).toLocaleTimeString() }}</time>
            {{ row.request?.callingAet ?? '?' }} · {{ row.request?.count ?? '?' }} 个实例 ·
            <template v-if="row.report">
              成功 {{ row.report.succeeded }} · 失败 {{ row.report.failed }} · {{ replyModes[row.report.mode] }}
              · <b :class="row.report.ok ? '' : 'bad'">{{ row.report.ok ? '已回报' : '回报失败' }}</b>
            </template>
            <template v-else-if="row.request?.diagnosis"><b class="bad">已拒绝</b></template>
            <template v-else>处理中</template>
          </summary>
          <p v-if="row.request?.diagnosis" class="bad">{{ row.request.diagnosis }}</p>
          <p v-if="row.report?.destination">回报目标：{{ row.report.destination }}</p>
          <p v-if="row.report?.diagnosis" class="bad">{{ row.report.diagnosis }}</p>
          <p v-for="f in row.report?.failures || []" :key="f.sopInstanceUid">
            {{ f.sopInstanceUid }} · {{ f.reason }} {{ f.reasonText }}
          </p>
          <p v-if="row.report?.failuresTruncated">失败实例较多，只列出前 1000 个</p>
        </details>
      </details>
      <details v-if="mppsRecords.length" open class="records">
        <summary>MPPS 记录（{{ mppsRecords.length }}）</summary>
        <details v-for="row in mppsRecords" :key="row.uid">
          <summary>
            <time>{{ new Date(row.time).toLocaleTimeString() }}</time>
            {{ row.callingAet }} · {{ row.status }} ·
            {{ row.match ? (row.match.matched ? '已对上工作列表' : '未排程') : '未对照' }} ·
            <b :class="row.findings.some(f => f.level === 'error') || row.rejected ? 'bad' : ''">
              {{ row.rejected ? '最近一次被拒绝' : '问题 ' + row.findings.length + ' 个' }}</b>
          </summary>
          <p>SOP Instance UID：{{ row.uid }}</p>
          <p v-if="row.match?.accessionNumber">Accession Number：{{ row.match.accessionNumber }}
            <span v-if="row.match.by"> · 按 {{ row.match.by }} 对照</span></p>
          <p v-if="row.rejected" class="bad">{{ row.rejected }}</p>
          <p v-for="(f, i) in row.findings" :key="i" :class="f.level === 'error' ? 'bad' : ''">
            {{ f.level === 'error' ? '错误' : '提醒' }} {{ f.code }}：{{ f.messageZh }}
            <template v-for="k in ['patientId', 'patientName', 'studyInstanceUid']" :key="k">
              <span v-if="f[k]">（MPPS：{{ f[k].mpps }}，工作列表：{{ f[k].worklist }}）</span>
            </template>
          </p>
        </details>
      </details>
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
.check { display: flex; gap: 8px; align-items: center; }
.settings, .records { margin: 8px 0; }
.settings summary, .records summary { cursor: pointer; color: var(--blue); }
.records details { margin-left: 12px; }
.records details summary { color: inherit; }
.bad { color: var(--red, #b42318); }
</style>
