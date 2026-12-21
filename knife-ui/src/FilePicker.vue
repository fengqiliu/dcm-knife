<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { query, request, upload } from './api.js'

/**
 * 浏览后端机器的文件。单选模式下点击文件触发 open；多选模式下用复选框选择文件或目录，v-model 为绝对路径数组。
 */
const props = defineProps({
  directoryOnly: Boolean,
  filesOnly: Boolean, // 多选时只能选文件，目录仅用于浏览
  noUpload: Boolean, // 上传接口只接收 DICOM 文件，选其他文件的页面不显示
  initialDir: String,
  multiple: { type: Boolean, default: false },
  modelValue: { type: Array, default: () => [] },
  active: { type: String, default: '' },
})
const emit = defineEmits(['open', 'update:modelValue', 'choose'])

const input = ref(null)
const busy = ref(false)
const progress = ref('')
const checked = ref([])
const downloads = computed(() => props.multiple ? props.modelValue : checked.value)

async function receive() {
  const files = Array.from(input.value.files)
  input.value.value = ''
  if (!files.length) return
  const dir = listing.value.path
  let count = 0
  busy.value = true
  problem.value = ''
  try {
    for (const file of files) {
      progress.value = file.name + ' · 上传中'
      await upload(dir, file, percent => {
        progress.value = (count + 1) + '/' + files.length + ' · ' + percent + '% · ' + file.name
      })
      count++
    }
  } catch (error) {
    problem.value = files[count].name + ' · ' + error.message + '，已停止后续上传'
  } finally {
    busy.value = false
    progress.value = '已上传 ' + count + ' / ' + files.length + ' 个文件'
    if (listing.value.path === dir) {
      const previous = problem.value
      await browse(dir)
      if (previous) problem.value = previous
    }
  }
}

async function download() {
  busy.value = true
  problem.value = ''
  progress.value = '正在准备下载…'
  const paths = [...downloads.value]
  try {
    const blob = await request('/api/files/download', 'POST', { paths }, true)
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = paths.length === 1 ? paths[0].split(/[\\/]/).pop() : 'files.zip'
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch (error) {
    problem.value = error.message
  } finally {
    busy.value = false
    progress.value = ''
  }
}

const roots = ref([])
const listing = ref(null)
const entries = computed(() => props.directoryOnly ? listing.value.entries.filter(e => e.directory) : listing.value.entries)
const pathInput = ref('')
const problem = ref('')
const chosen = computed(() => new Set(props.modelValue))

async function browse(path) {
  problem.value = ''
  try {
    listing.value = await request(query('/api/files', { path }))
    checked.value = []
    pathInput.value = listing.value.path
  } catch (error) {
    problem.value = error.message
  }
}

function toggle(path) {
  const next = chosen.value.has(path) ? props.modelValue.filter(p => p !== path) : [...props.modelValue, path]
  emit('update:modelValue', next)
}

function click(entry) {
  if (entry.directory) browse(entry.path)
  else if (props.multiple) toggle(entry.path)
  else emit('open', entry.path)
}

// 原生窗口外壳（knife-shell）把拖入的文件以绝对路径交给页面；普通浏览器拿不到路径，不会触发这两个事件。
const root = ref(null)
const dragging = ref(false)
const accepting = () => listing.value && !busy.value && root.value.offsetParent && !root.value.closest('[inert]')

function drag(event) {
  dragging.value = event.detail.active && !!accepting()
}

async function drop(event) {
  dragging.value = false
  if (!accepting()) return
  const items = event.detail.items
  const first = items[0]
  if (!first) return
  if (props.multiple) {
    const picked = props.filesOnly ? items.filter(item => !item.directory) : items
    if (picked.length) emit('update:modelValue', [...new Set([...props.modelValue, ...picked.map(item => item.path)])])
    else await browse(first.path)
    return
  }
  await browse(first.directory ? first.path : first.parent)
  if (!first.directory && !props.directoryOnly) emit('open', first.path)
}

onMounted(() => {
  window.addEventListener('dcmknife-drag', drag)
  window.addEventListener('dcmknife-drop', drop)
})
onBeforeUnmount(() => {
  window.removeEventListener('dcmknife-drag', drag)
  window.removeEventListener('dcmknife-drop', drop)
})

defineExpose({ browse })

onMounted(async () => {
  try {
    roots.value = await request('/api/files/roots')
    if (roots.value.length) await browse(props.initialDir || roots.value[0].path)
  } catch (error) {
    problem.value = error.message
  }
})
</script>

<template>
  <section ref="root" class="sheet browser" :class="{ dragging }" aria-label="文件浏览">
    <div class="toolbar column">
      <select aria-label="起始位置" @change="browse($event.target.value)">
        <option v-for="root in roots" :key="root.path" :value="root.path">{{ root.label }}</option>
      </select>
      <form class="path-row" @submit.prevent="browse(pathInput)">
        <input v-model="pathInput" aria-label="当前路径" class="mono" placeholder="输入绝对路径后回车">
      </form>
      <div class="picker-actions">
        <button v-if="directoryOnly" type="button" :disabled="!listing" @click="emit('choose', listing.path)">使用当前目录</button>
        <input v-if="!directoryOnly" ref="input" type="file" multiple hidden @change="receive">
        <button v-if="!directoryOnly && !noUpload" type="button" :disabled="busy || !listing" @click="input.click()">上传 DICOM</button>
        <button v-if="!directoryOnly" type="button" :disabled="busy || !downloads.length" @click="download">下载已选（{{ downloads.length }}）</button>
        <button type="button" :disabled="!listing?.parent" @click="browse(listing.parent)">↑ 上一级</button>
        <button v-if="multiple && !filesOnly && listing" type="button" :disabled="chosen.has(listing.path)"
          @click="toggle(listing.path)">选中当前目录</button>
      </div>
    </div>
    <p v-if="progress" role="status" class="feedback">{{ progress }}</p>
    <p v-if="problem" class="feedback failure" role="alert">{{ problem }}</p>
    <p v-if="listing?.truncated" class="feedback">只显示前 2000 项，请输入更具体的路径。</p>
    <ul v-if="listing" class="entries">
      <li v-for="entry in entries" :key="entry.path" class="pickable">
        <input v-if="multiple && !(filesOnly && entry.directory)" type="checkbox" :checked="chosen.has(entry.path)" :aria-label="'选择 ' + entry.name"
          @change="toggle(entry.path)">
        <input v-else-if="!entry.directory" v-model="checked" type="checkbox" :value="entry.path"
          :aria-label="'下载选择 ' + entry.name">
        <button type="button" :class="{ active: entry.path === active || chosen.has(entry.path) }" @click="click(entry)">
          <span aria-hidden="true">{{ entry.directory ? '▸' : '·' }}</span>{{ entry.name }}
        </button>
      </li>
      <li v-if="!entries.length" class="muted">空目录</li>
    </ul>
    <div v-if="multiple" class="chosen">
      <strong>已选 {{ modelValue.length }} 项</strong>
      <ul>
        <li v-for="path in modelValue" :key="path">
          <span class="mono">{{ path }}</span>
          <button type="button" :aria-label="'移除 ' + path" @click="toggle(path)">×</button>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.dragging { outline: 3px dashed var(--blue); outline-offset: -3px; }
</style>
