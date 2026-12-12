<script setup>
import { computed, ref } from 'vue'
import { request } from './api.js'

const props = defineProps({ path: String })
const fields = {
  patientId: '患者 ID', patientName: '患者姓名', patientBirthDate: '出生日期 YYYYMMDD',
  patientSex: '性别', accessionNumber: '检查号', modality: '设备类型',
  scheduledStationAet: '预约设备 AE', scheduledStartDate: '预约日期 YYYYMMDD',
  scheduledStartTime: '预约时间 HHMMSS', scheduledProcedureStepId: '预约步骤 ID',
  scheduledProcedureStepDescription: '预约步骤描述', requestedProcedureId: '申请项目 ID',
  requestedProcedureDescription: '申请项目描述', referringPhysicianName: '申请医生',
  studyInstanceUid: 'Study Instance UID', specificCharacterSet: '字符集（默认 ISO_IR 192）',
}
const dialog = ref(null)
const picker = ref(null)
const target = ref('')
const draft = ref(null)
const row = ref(null)
const index = ref(0)
const page = ref(0)
const dirty = ref(false)
const busy = ref(false)
const message = ref('')
const error = ref('')
const rows = computed(() => draft.value?.entries || [])
const total = computed(() => Math.max(1, Math.ceil(rows.value.length / 10)))
const visible = computed(() => rows.value.slice(page.value * 10, page.value * 10 + 10))
function post(action, data) {
  if (new Blob([JSON.stringify(data)]).size > 1048576) {
    throw new Error('请求超过 1 MiB，请拆分工作列表或使用外部编辑器。')
  }
  return request('/api/scp/mwl/worklist/' + action, 'POST', data)
}

async function run(work) {
  busy.value = true
  error.value = message.value = ''
  try {
    await work()
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

function open() {
  target.value = props.path
  draft.value = null
  dirty.value = false
  row.value = null
  page.value = 0
  dialog.value.showModal()
  run(async () => { draft.value = await post('open', { path: target.value }) })
}

function close() {
  if (busy.value || ((dirty.value || row.value) && !confirm('放弃未保存的编辑？'))) return
  dialog.value.close()
  draft.value = row.value = null
}

function edit(i) {
  index.value = i
  row.value = { ...rows.value[i] }
  message.value = error.value = ''
}

function apply() {
  if (!Object.values(row.value).some(value => value?.trim())) {
    error.value = '请至少填写一个字段'
    return
  }
  rows.value[index.value] = row.value
  page.value = Math.floor(index.value / 10)
  dirty.value = true
  row.value = null
  error.value = ''
}

function remove(i) {
  if (!confirm('从草稿中删除第 ' + (i + 1) + ' 条预约？')) return
  rows.value.splice(i, 1)
  page.value = Math.min(page.value, total.value - 1)
  dirty.value = true
  message.value = ''
}

function importFile() {
  const file = picker.value.files[0]
  picker.value.value = ''
  if (!file) return
  run(async () => {
    const format = file.name.split('.').pop().toLowerCase()
    if (file.size > 1048576) throw new Error('文件超过 1 MiB，请拆分后导入。')
    const bytes = await file.arrayBuffer()
    let text
    try {
      text = new TextDecoder('utf-8', { fatal: true }).decode(bytes)
    } catch {
      throw new Error('文件编码无效，请转换为 UTF-8 后重试。')
    }
    const added = await post('import', { format, text })
    if (added.length) {
      page.value = Math.floor(rows.value.length / 10)
      draft.value.entries = rows.value.concat(added)
      dirty.value = true
    }
    message.value = '已追加 ' + added.length + ' 条预约到草稿'
  })
}

function save() {
  if (!confirm('将 ' + rows.value.length + ' 条预约写入 ' + target.value + '？已有文件内容将被替换。')) return
  run(async () => {
    draft.value = await post('save', { path: target.value, document: draft.value })
    dirty.value = false
    message.value = '已保存，下次查询自动加载'
  })
}
</script>

<template>
  <div class="editor">
    <button :disabled="!path || busy" @click="open">编辑工作列表</button>
    <dialog ref="dialog" aria-label="编辑工作列表" @cancel.prevent="close">
      <div class="panel-heading">
        <h2>工作列表 {{ dirty ? '· 未保存' : '' }}</h2>
        <button :disabled="busy" @click="close">关闭</button>
      </div>
      <p class="path">{{ target }}</p>
      <form v-if="row" @submit.prevent="apply">
        <div class="fields">
          <label v-for="(label, key) in fields" :key="key">{{ label }}
            <input v-model="row[key]" autocomplete="off">
          </label>
        </div>
        <div class="actions">
          <button class="primary">应用到草稿</button>
          <button type="button" @click="row = null; error = ''">取消</button>
        </div>
      </form>
      <template v-else-if="draft">
        <div class="toolbar">
          <div class="actions">
            <button :disabled="busy" @click="edit(rows.length)">新增预约</button>
            <button :disabled="busy" @click="picker.click()">追加导入 JSON / CSV</button>
            <input ref="picker" type="file" hidden accept=".json,.csv" @change="importFile">
          </div>
          <button class="primary" :disabled="busy || (!dirty && draft.revision !== 'new')" @click="save">保存文件</button>
        </div>
        <div class="table-wrap">
          <table>
            <thead><tr><th>患者 ID</th><th>姓名</th><th>检查号</th><th>设备</th><th>预约日期 / 时间</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="(item, i) in visible" :key="i">
                <td>{{ item.patientId }}</td><td>{{ item.patientName }}</td><td>{{ item.accessionNumber }}</td>
                <td>{{ item.modality }}</td><td>{{ item.scheduledStartDate }} {{ item.scheduledStartTime }}</td>
                <td class="actions">
                  <button :disabled="busy" @click="edit(page * 10 + i)">编辑</button>
                  <button :disabled="busy" @click="remove(page * 10 + i)">删除</button>
                </td>
              </tr>
              <tr v-if="!rows.length"><td colspan="6">暂无预约，可新增或导入。保存后才会写入文件。</td></tr>
            </tbody>
          </table>
        </div>
        <div class="table-footer">
          <span>共 {{ rows.length }} 条 · 第 {{ page + 1 }} / {{ total }} 页</span>
          <div v-if="total > 1" class="actions">
            <button :disabled="!page" @click="page--">上一页</button>
            <button :disabled="page + 1 >= total" @click="page++">下一页</button>
          </div>
        </div>
      </template>
      <p v-if="error" role="alert" class="feedback failure">{{ error }}</p>
      <p v-else-if="message || busy" class="path" role="status">{{ busy ? '处理中…' : message }}</p>
    </dialog>
  </div>
</template>

<style scoped>
.editor { padding: 0 20px 16px; }
dialog { width: min(960px, 95vw); border: 0; padding: 0; border-radius: 12px; color: inherit; }
dialog::backdrop { background: #112f5080; }
.path { margin: 12px 20px; overflow-wrap: anywhere; font-size: 14px; }
.fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(205px, 1fr)); gap: 12px; }
.toolbar, .actions { flex-wrap: wrap; }
td { max-width: 220px; overflow-wrap: anywhere; }
</style>
