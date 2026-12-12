<script setup>
import { computed, onMounted, ref } from 'vue'
import { request } from './api.js'
import DiagnosisReport from './DiagnosisReport.vue'
import RetrievePanel from './RetrievePanel.vue'

const labels = {
  PatientName: '患者姓名', PatientID: '患者 ID', PatientBirthDate: '出生日期', PatientSex: '性别',
  NumberOfPatientRelatedStudies: '检查数', StudyDate: '检查日期', StudyTime: '检查时间',
  AccessionNumber: '检查号', StudyID: '检查 ID', StudyDescription: '检查描述',
  ModalitiesInStudy: '检查设备类型', StudyInstanceUID: '检查 UID', NumberOfStudyRelatedInstances: '影像数',
  SeriesNumber: '序列号', Modality: '设备类型', SeriesDescription: '序列描述',
  SeriesInstanceUID: '序列 UID', NumberOfSeriesRelatedInstances: '影像数',
  InstanceNumber: '影像号', SOPInstanceUID: '实例 UID', SOPClassUID: 'SOP 类 UID',
}
const levels = { PATIENT: '患者', STUDY: '检查', SERIES: '序列', IMAGE: '影像' }
const next = { PATIENT: 'STUDY', STUDY: 'SERIES', SERIES: 'IMAGE' }
const identity = { PATIENT: 'PatientID', STUDY: 'StudyInstanceUID', SERIES: 'SeriesInstanceUID' }
const outcomes = { ESTABLISHED: '已建立', REJECTED: '被拒绝', ABORTED: '中止', FAILED: '失败' }
const fields = {
  PATIENT: ['PatientID', 'PatientName', 'PatientBirthDate', 'PatientSex'],
  STUDY: ['StudyDate', 'AccessionNumber', 'ModalitiesInStudy', 'StudyDescription', 'StudyID', 'StudyInstanceUID'],
  SERIES: ['Modality', 'SeriesNumber', 'SeriesDescription', 'SeriesInstanceUID'],
  IMAGE: ['InstanceNumber', 'SOPInstanceUID', 'SOPClassUID'],
}
const columns = {
  PATIENT: [...fields.PATIENT, 'NumberOfPatientRelatedStudies'],
  STUDY: ['PatientID', 'PatientName', 'StudyDate', 'StudyTime', 'AccessionNumber', 'ModalitiesInStudy',
    'StudyDescription', 'StudyID', 'NumberOfStudyRelatedInstances', 'StudyInstanceUID'],
  SERIES: ['SeriesNumber', 'Modality', 'SeriesDescription', 'NumberOfSeriesRelatedInstances', 'SeriesInstanceUID'],
  IMAGE: fields.IMAGE,
}
const nodes = ref([])
const form = ref({ node: '', model: 'study-root', level: 'STUDY', keys: {}, maxResults: 1000 })
const history = ref([])
const current = computed(() => history.value.at(-1))
const busy = ref(false)
const problem = ref('')
const reporting = ref(false)
const pageSize = 20
const offset = computed(() => (current.value.page - 1) * pageSize)
const visible = computed(() => current.value.result.matches.slice(offset.value, offset.value + pageSize))
const patientRoot = computed(() => form.value.model === 'patient-root')
const parents = computed(() => {
  const keys = []
  if (patientRoot.value && form.value.level !== 'PATIENT') keys.push('PatientID')
  if (['SERIES', 'IMAGE'].includes(form.value.level)) keys.push('StudyInstanceUID')
  if (form.value.level === 'IMAGE') keys.push('SeriesInstanceUID')
  return keys
})
const criteria = computed(() => {
  if (!patientRoot.value && form.value.level === 'STUDY') return ['PatientID', 'PatientName', ...fields.STUDY]
  return fields[form.value.level]
})

function clear() {
  history.value = []
  problem.value = ''
  form.value.keys = {}
}

function changeModel() {
  form.value.level = patientRoot.value ? 'PATIENT' : 'STUDY'
  clear()
}

function restore(index) {
  history.value = history.value.slice(0, index + 1)
  const { query } = current.value
  form.value = { ...query, keys: { ...query.keys } }
  problem.value = ''
}

async function search(child = false) {
  if (busy.value) return
  const query = { ...form.value, keys: { ...form.value.keys } }
  busy.value = true
  problem.value = ''
  try {
    const result = await request('/api/query/find', 'POST', query)
    const entry = { query, result, page: 1, selected: [] }
    history.value = child ? [...history.value, entry] : [entry]
  } catch (error) {
    if (child) restore(history.value.length - 1)
    else history.value = []
    problem.value = error.message
  } finally {
    busy.value = false
  }
}

function childKeys(row) {
  const { level, model, keys } = current.value.query
  const id = row[identity[level]]
  if (level !== 'PATIENT' && keys[identity[level]] && keys[identity[level]] !== id) return null
  if (level !== 'PATIENT' && !/^[0-9]+(\.[0-9]+)+$/.test(id)) return null
  if (typeof id !== 'string' || !id.trim() || /[*?\\]/.test(id)) return null
  const result = { [identity[level]]: id }
  if (level !== 'PATIENT' && model === 'patient-root') result.PatientID = keys.PatientID
  if (level === 'SERIES') result.StudyInstanceUID = keys.StudyInstanceUID
  for (const [field, value] of Object.entries(result)) {
    if (row[field] && row[field] !== value) return null
  }
  return result
}

function drill(row) {
  const keys = childKeys(row)
  if (!keys) return
  const { query } = current.value
  form.value = { ...query, level: next[query.level], keys }
  search(true)
}

onMounted(async () => {
  try {
    nodes.value = await request('/api/nodes')
    form.value.node = nodes.value[0]?.name || ''
  } catch (error) {
    problem.value = error.message
  }
})
</script>

<template>
  <main class="files-main">
    <div class="heading">
      <div>
        <h1>查询与获取</h1>
        <p>使用 C-FIND 查询远端节点。点击下一级继续查询，或勾选记录后通过 C-MOVE 发送至目标 AE、通过 C-GET 收到服务端目录。</p>
      </div>
    </div>
    <div class="stack">
      <form class="sheet" @submit.prevent="search()">
        <fieldset :disabled="busy">
          <label>目标节点
            <select v-model="form.node" required @change="clear">
              <option v-for="n in nodes" :key="n.name" :value="n.name">{{ n.name }} · {{ n.aet }}@{{ n.host }}:{{ n.port }}{{ n.production ? ' · 生产' : '' }}</option>
            </select>
          </label>
          <label>查询模型
            <select v-model="form.model" @change="changeModel">
              <option value="study-root">Study Root · 检查根</option>
              <option value="patient-root">Patient Root · 患者根</option>
            </select>
          </label>
          <label>查询层级
            <select v-model="form.level" @change="clear">
              <option v-for="(name, key) in levels" :key="key" :value="key" :disabled="key === 'PATIENT' && !patientRoot">{{ name }}</option>
            </select>
          </label>
          <label>最多接收条数<input v-model.number="form.maxResults" type="number" min="1" max="1000" required></label>
        </fieldset>
        <fieldset :disabled="busy">
          <label v-for="key in [...parents, ...criteria]" :key="key">{{ labels[key] }}{{ parents.includes(key) ? '（必填）' : '' }}
            <input v-model.trim="form.keys[key]" :required="parents.includes(key)" autocomplete="off"
              :placeholder="key.endsWith('Date') ? 'YYYYMMDD 或起止日期用 - 连接' : key">
          </label>
        </fieldset>
        <div class="actions">
          <button class="primary" :disabled="busy || !form.node">{{ busy ? '查询中…' : '查询' }}</button>
          <button type="button" :disabled="busy" @click="clear">清空条件</button>
          <small v-if="!nodes.length">请先到 <a href="#/nodes">节点管理</a> 添加支持 C-FIND 的节点。</small>
          <small v-else>姓名可用 * 和 ? 匹配。例：张*、20261201-20261212。空条件将查询全部匹配项，达到上限后请求取消。</small>
        </div>
      </form>
      <p v-if="problem" class="feedback failure" role="alert">{{ problem }}</p>
      <section v-if="current && !busy" class="sheet">
        <div class="panel-heading">
          <div class="actions">
            <button v-for="(entry, i) in history" :key="i" :disabled="entry === current" @click="restore(i)">
              {{ levels[entry.query.level] }} · {{ entry.result.count }}
            </button>
          </div>
          <span>{{ current.query.node }} · {{ current.result.finalStatus?.hex || '无最终状态' }} {{ current.result.finalStatus?.messageZh }}</span>
          <button v-if="current.result.report" @click="reporting = true">关联诊断</button>
        </div>
        <p v-if="current.result.error" class="feedback failure" role="alert">
          {{ current.result.error.message }}<small>{{ current.result.finalStatus?.hintZh || current.result.error.hint }}</small>
        </p>
        <p v-if="current.result.truncated" class="feedback warning">已达到 {{ current.query.maxResults }} 条上限，结果可能不完整，请缩小查询范围。</p>
        <div v-if="current.result.count" class="table-wrap">
          <table>
            <thead><tr><th>选择</th><th v-if="next[current.query.level]">下一级</th>
              <th v-for="key in columns[current.query.level]" :key="key">{{ labels[key] }}</th></tr></thead>
            <tbody>
              <tr v-for="(row, i) in visible" :key="offset + i">
                <td><input v-model="current.selected" type="checkbox" :value="offset + i" :aria-label="'选择第 ' + (offset + i + 1) + ' 条'"></td>
                <td v-if="next[current.query.level]">
                  <button v-if="childKeys(row)" @click="drill(row)">查{{ levels[next[current.query.level]] }}</button>
                  <small v-else>标识缺失或不一致</small>
                </td>
                <td v-for="key in columns[current.query.level]" :key="key">{{ Array.isArray(row[key]) ? row[key].join('、') : row[key] || '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else-if="!current.result.error" class="empty">没有匹配记录，请调整查询条件。</p>
        <div v-if="current.result.count" class="table-footer">
          <span>共 {{ current.result.count }} 条 · 已选 {{ current.selected.length }} 条 · 第 {{ current.page }} / {{ Math.ceil(current.result.count / pageSize) }} 页</span>
          <div class="actions">
            <button :disabled="current.page <= 1" @click="current.page--">上一页</button>
            <button :disabled="offset + pageSize >= current.result.count" @click="current.page++">下一页</button>
          </div>
        </div>
      </section>
      <RetrievePanel :entry="busy ? null : current" :nodes="nodes" :levels="levels"
        @submitted="id => { if (current?.result.queryId === id) current.selected = [] }" />
    </div>
    <DiagnosisReport v-if="reporting && current" :report="current.result.report"
      :outcome="outcomes[current.result.report.outcome]" direction="发起" @close="reporting = false" />
  </main>
</template>

<style scoped>
fieldset { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; border: 0; margin: 0; padding: 0; min-width: 0; }
label { min-width: 0; }
.actions, .panel-heading { align-items: center; flex-wrap: wrap; }
small { color: var(--muted); }
td { white-space: nowrap; font-size: 14px; }
tbody tr:hover { background: #f3f8fe; }
@media (max-width: 960px) { fieldset { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 540px) { fieldset { grid-template-columns: 1fr; } }
</style>
