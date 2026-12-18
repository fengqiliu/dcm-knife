<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { request } from './api.js'
import FilePicker from './FilePicker.vue'
import TaskView from './TaskView.vue'

const MODES = [
  { key: 'edit', label: '批量修改' },
  { key: 'anon', label: '脱敏' },
  { key: 'charset-fix', label: '字符集修复' },
  { key: 'transcode', label: 'JPEG XL 无损压缩' },
  { key: 'gen', label: '生成测试数据' },
]
const SOURCES = ['GB18030', 'GBK', 'ISO 2022 IR 58', 'ISO_IR 192', 'ISO_IR 100']
const TARGETS = [{ value: 'ISO_IR 192', label: 'UTF-8（ISO_IR 192）' }, { value: 'GB18030', label: 'GB18030' }]

const mode = ref('edit')
const inputs = ref([])
const outputDir = ref('')
const outputTouched = ref(false)
const inPlace = ref(false)
const sets = ref([{ path: '', value: '' }])
const deletes = ref([''])
const anon = ref({ keepUids: false, keepPrivate: false, patientNamePattern: 'ANON^{n}', patientIdPattern: 'ANON{n}' })
const fixFrom = ref('GB18030')
const fixTo = ref('ISO_IR 192')
const busy = ref(false)
const problem = ref(null)
const taskId = ref('')
const history = ref([])

const generating = computed(() => mode.value === 'gen')
const template = ref('builtin:CT')
const fileTemplate = ref('')
const output = ref('')
const generation = ref({ studies: 1, series: 1, instances: 1, patientId: 'TEST{n}', patientName: 'TEST^{n}' })
const count = computed(() => generation.value.studies * generation.value.series * generation.value.instances)
const canInPlace = computed(() => !generating.value && mode.value !== 'anon' && mode.value !== 'transcode')

watch(inputs, value => {
  if (outputTouched.value || !value.length) return
  const first = value[0]
  const sep = first.includes('\\') ? '\\' : '/'
  const parent = first.slice(0, first.lastIndexOf(sep)) || first
  outputDir.value = parent + sep + 'dcmknife-out'
})

async function refresh() {
  history.value = (await request('/api/tasks')).filter(t => MODES.some(mode => mode.key === t.kind))
}

function body() {
  if (generating.value) return {
    ...generation.value, outputDir: output.value, template: template.value || fileTemplate.value,
  }
  const target = inPlace.value && canInPlace.value ? { inPlace: true } : { outputDir: outputDir.value.trim() }
  if (mode.value === 'edit') {
    const s = {}
    for (const row of sets.value) if (row.path.trim()) s[row.path.trim()] = row.value
    return { inputs: inputs.value, sets: s, deletes: deletes.value.map(d => d.trim()).filter(Boolean), ...target }
  }
  if (mode.value === 'anon') return { inputs: inputs.value, outputDir: outputDir.value.trim(), ...anon.value }
  if (mode.value === 'transcode') return { inputs: inputs.value, outputDir: outputDir.value.trim(), to: 'jxl-lossless' }
  return { inputs: inputs.value, from: fixFrom.value, to: fixTo.value, ...target }
}

async function start() {
  busy.value = true
  problem.value = null
  try {
    const task = await request('/api/tasks/' + mode.value, 'POST', body())
    taskId.value = task.id
    await refresh()
  } catch (error) {
    problem.value = error
  } finally {
    busy.value = false
  }
}

onMounted(() => refresh().catch(error => { problem.value = error }))
</script>

<template>
  <main class="files-main">
    <div class="heading">
      <div>
        <h1>批处理</h1>
        <p>批量修改 tag、脱敏、修复字符集、无损压缩为 JPEG XL，或从内置图案与文件模板生成测试影像。</p>
      </div>
    </div>
    <div class="workbench">
      <FilePicker v-if="generating" :key="template ? 'directory' : 'file'" :directory-only="!!template"
        :active="fileTemplate" @choose="dir => output = dir" @open="file => fileTemplate = file" />
      <FilePicker v-else v-model="inputs" multiple />
      <div class="stack">
        <section class="sheet">
          <div class="tabs" role="tablist">
            <button v-for="m in MODES" :key="m.key" type="button" role="tab" :aria-selected="mode === m.key"
              :class="{ active: mode === m.key }" @click="mode = m.key">{{ m.label }}</button>
          </div>
          <form class="panel-body form-grid" @submit.prevent="start">
            <template v-if="generating">
              <label>生成模板
                <select v-model="template">
                  <option v-for="m in ['CT', 'MR', 'CR', 'DX', 'US']" :key="m" :value="'builtin:' + m">{{ m }} · 内置合成图案</option>
                  <option value="">使用 DICOM 文件</option>
                </select>
              </label>
              <template v-if="!template">
                <label>模板文件<input v-model.trim="fileTemplate" required placeholder="从左侧选择一个 DICOM 文件"></label>
                <p class="feedback warning">文件模板保留原始像素及其他信息，可能含患者隐私。请使用已授权的脱敏模板。</p>
              </template>
              <div class="gen-counts">
                <label>检查数<input v-model.number="generation.studies" type="number" min="1" max="100000" required></label>
                <label>每检查序列数<input v-model.number="generation.series" type="number" min="1" max="100000" required></label>
                <label>每序列实例数<input v-model.number="generation.instances" type="number" min="1" max="100000" required></label>
              </div>
              <label>患者 ID 规则<input v-model="generation.patientId" required></label>
              <label>患者姓名规则<input v-model="generation.patientName" required></label>
              <small>用 {n} 代入从 1 开始的检查序号。每批最多 100000 个文件，仅供联调。</small>
              <label>输出目录<input v-model.trim="output" required placeholder="服务端绝对路径"></label>
              <button class="primary" :disabled="busy || count < 1 || count > 100000">生成 {{ count }} 个实例</button>
            </template>
            <template v-else-if="mode === 'edit'">
              <fieldset>
                <legend>设置 tag（路径可写关键字或 (gggg,eeee)，私有 tag 要加 :VR）</legend>
                <div v-for="(row, i) in sets" :key="'s' + i" class="row">
                  <input v-model="row.path" class="mono" placeholder="PatientID 或 (0010,0020)" aria-label="tag 路径">
                  <input v-model="row.value" placeholder="新值，多值用 \ 分隔" aria-label="新值">
                  <button type="button" aria-label="删除这一行" @click="sets.splice(i, 1)">×</button>
                </div>
                <button type="button" @click="sets.push({ path: '', value: '' })">＋ 设置一项</button>
              </fieldset>
              <fieldset>
                <legend>删除 tag</legend>
                <div v-for="(d, i) in deletes" :key="'d' + i" class="row">
                  <input v-model="deletes[i]" class="mono" placeholder="AccessionNumber 或 (0008,0050)" aria-label="要删除的 tag">
                  <button type="button" aria-label="删除这一行" @click="deletes.splice(i, 1)">×</button>
                </div>
                <button type="button" @click="deletes.push('')">＋ 删除一项</button>
              </fieldset>
            </template>
            <template v-else-if="mode === 'anon'">
              <label>姓名规则<input v-model="anon.patientNamePattern" class="mono"></label>
              <label>ID 规则<input v-model="anon.patientIdPattern" class="mono"></label>
              <label class="check"><input v-model="anon.keepUids" type="checkbox"> 保留原 UID（默认按批次一致地重映射）</label>
              <label class="check"><input v-model="anon.keepPrivate" type="checkbox"> 保留私有 tag</label>
              <p class="muted">按 DICOM PS3.15 附录 E 基础脱敏配置处理。映射表单独保存，含原始患者信息。</p>
            </template>
            <p v-else-if="mode === 'transcode'" class="muted">压缩后逐帧核对像素，一致才写出。原文件不变，实例 UID 保留。已是 JPEG XL、可能有损或没有像素的文件会跳过。</p>
            <template v-else>
              <label>实际编码<select v-model="fixFrom"><option v-for="c in SOURCES" :key="c">{{ c }}</option></select></label>
              <label>写成<select v-model="fixTo"><option v-for="t in TARGETS" :key="t.value" :value="t.value">{{ t.label }}</option></select></label>
            </template>
            <label v-if="!generating && !(inPlace && canInPlace)">输出目录<input v-model="outputDir" class="mono" required @input="outputTouched = true"></label>
            <label v-if="canInPlace" class="check"><input v-model="inPlace" type="checkbox"> 原地修改（保留 .bak 备份）</label>
            <button v-if="!generating" class="primary" :disabled="busy || !inputs.length">
              {{ inPlace && canInPlace ? '原地处理并备份' : '开始处理' }}（{{ inputs.length }} 项）
            </button>
          </form>
          <p v-if="problem" class="feedback failure" role="alert">{{ problem.message }}<small v-if="problem.hint">{{ problem.hint }}</small></p>
        </section>
        <TaskView v-if="taskId" :task-id="taskId" @finished="refresh" />
        <section v-if="history.length" class="sheet">
          <div class="panel-heading"><h2>本次运行的批处理任务</h2></div>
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

<style scoped>
.gen-counts { display: grid; grid-template-columns: repeat(auto-fit, minmax(125px, 1fr)); gap: 10px; }
</style>
