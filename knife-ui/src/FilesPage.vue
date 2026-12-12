<script setup>
import { computed, onMounted, ref } from 'vue'
import { query, request } from './api.js'

const NOT_EDITABLE = ['SQ', 'OB', 'OW', 'OF', 'OD', 'OL', 'OV', 'UN']
const SOURCES = ['GB18030', 'GBK', 'ISO 2022 IR 58', 'ISO_IR 192', 'ISO_IR 100']
const TARGETS = [{ value: 'ISO_IR 192', label: 'UTF-8（ISO_IR 192）' }, { value: 'GB18030', label: 'GB18030' }]

const roots = ref([])
const listing = ref(null)
const pathInput = ref('')
const browseProblem = ref('')
const selected = ref('')
const inspected = ref(null)
const inspectProblem = ref(null)
const thumbUrl = ref('')
const thumbProblem = ref(null)
const search = ref('')
const collapsed = ref(new Set())
const editingKey = ref('')
const draft = ref('')
const pending = ref([])
const outputDir = ref('')
const inPlace = ref(false)
const fixFrom = ref('GB18030')
const fixTo = ref('ISO_IR 192')
const busy = ref(false)
const writeProblem = ref(null)
const written = ref(null)
let openSeq = 0

const charset = computed(() => inspected.value?.charset)
const rows = computed(() => flatten(inspected.value?.dataset || [], '', 0, search.value.trim().toLowerCase()))
const separator = computed(() => (selected.value.includes('\\') ? '\\' : '/'))

function display(node) {
  if (node.bulkData) return node.bulkData
  if (node.items) return `${node.items.length} 个项目`
  return (node.values || []).join('\\')
}

function matches(node, term) {
  return [node.tag, node.keyword, display(node)].some(value => value?.toLowerCase().includes(term))
}

/** 把 tag 树展开成行。搜索时保留命中项的祖先序列，并忽略折叠状态。 */
function flatten(nodes, prefix, depth, term) {
  const result = []
  for (const node of nodes) {
    const path = prefix + node.tag
    const self = { key: path, depth, node, path, kind: 'node' }
    if (!node.items) {
      if (!term || matches(node, term)) result.push(self)
      continue
    }
    const children = []
    node.items.forEach((item, index) => {
      const itemPath = `${path}[${index}]`
      const inner = flatten(item, itemPath + '.', depth + 2, term)
      if (!term || inner.length) {
        children.push({ key: itemPath, depth: depth + 1, kind: 'item', label: `项目 ${index + 1}` }, ...inner)
      }
    })
    if (term ? matches(node, term) || children.length : true) {
      result.push(self)
      if (term || !collapsed.value.has(path)) result.push(...children)
    }
  }
  return result
}

function toggle(path) {
  const next = new Set(collapsed.value)
  next.has(path) ? next.delete(path) : next.add(path)
  collapsed.value = next
}

function editable(node) {
  return !node.bulkData && !node.items && !NOT_EDITABLE.includes(node.vr)
}

function pendingFor(path) {
  return pending.value.find(change => change.path === path)
}

function startEdit(row) {
  editingKey.value = row.key
  draft.value = pendingFor(row.path)?.value ?? (row.node.values || []).join('\\')
}

function stage(row, remove = false) {
  pending.value = pending.value.filter(change => change.path !== row.path)
  pending.value.push({ path: row.path, vr: row.node.vr, label: row.node.keyword || row.node.tag, value: remove ? null : draft.value })
  editingKey.value = ''
}

function unstage(path) {
  pending.value = pending.value.filter(change => change.path !== path)
}

async function browse(path) {
  browseProblem.value = ''
  try {
    listing.value = await request(query('/api/files', { path }))
    pathInput.value = listing.value.path
  } catch (error) {
    browseProblem.value = error.message
  }
}

async function open(path) {
  const seq = ++openSeq
  selected.value = path
  inspected.value = null
  inspectProblem.value = null
  thumbProblem.value = null
  written.value = null
  writeProblem.value = null
  pending.value = []
  editingKey.value = ''
  collapsed.value = new Set()
  const sep = path.includes('\\') ? '\\' : '/'
  outputDir.value = path.slice(0, path.lastIndexOf(sep)) + sep + 'dcmknife-out'
  inPlace.value = false
  try {
    const result = await request(query('/api/files/inspect', { path }))
    if (seq !== openSeq) return
    inspected.value = result
    fixFrom.value = result.charset?.suggested || 'GB18030'
    thumbUrl.value = query('/api/files/thumbnail', { path, t: Date.now() })
  } catch (error) {
    if (seq === openSeq) inspectProblem.value = error
  }
}

async function explainThumbnail() {
  try {
    await request(thumbUrl.value)
  } catch (error) {
    thumbProblem.value = error
  }
}

function target() {
  return inPlace.value ? { inPlace: true } : { outputDir: outputDir.value.trim() }
}

async function write(path, data) {
  // 以已显示的检查结果为准，避免切换文件期间把修改发给另一个文件
  const file = inspected.value?.path
  if (!file) return
  busy.value = true
  writeProblem.value = null
  written.value = null
  try {
    const result = await request(path, 'POST', { path: file, ...target(), ...data })
    pending.value = []
    if (result.output === file) {
      // 原地修改后文件内容已变，重新读取，避免在旧视图上重复修改
      const keepDir = outputDir.value
      await open(file)
      outputDir.value = keepDir
      inPlace.value = true
    }
    written.value = result
  } catch (error) {
    writeProblem.value = error
  } finally {
    busy.value = false
  }
}

function saveEdits() {
  const sets = {}
  const deletes = []
  for (const change of pending.value) {
    if (change.value === null) deletes.push(change.path)
    else sets[`${change.path}:${change.vr}`] = change.value
  }
  return write('/api/files/edit', { sets, deletes })
}

function fixCharset() {
  return write('/api/files/charset-fix', { from: fixFrom.value, to: fixTo.value })
}

function openWritten() {
  const output = written.value.output
  open(output)
  browse(output.slice(0, output.lastIndexOf(separator.value)) || output)
}

onMounted(async () => {
  try {
    roots.value = await request('/api/files/roots')
    if (roots.value.length) await browse(roots.value[0].path)
  } catch (error) {
    browseProblem.value = error.message
  }
})
</script>

<template>
  <main class="files-main">
    <div class="heading">
      <div>
        <h1>文件检查</h1>
        <p>浏览本机文件，查看和修改 tag，预览首帧，诊断并修复字符集。修改默认写到新目录。</p>
      </div>
    </div>
    <div class="inspector">
      <section class="sheet browser" aria-label="文件浏览">
        <div class="toolbar column">
          <select aria-label="起始位置" @change="browse($event.target.value)">
            <option v-for="root in roots" :key="root.path" :value="root.path">{{ root.label }}</option>
          </select>
          <form class="path-row" @submit.prevent="browse(pathInput)">
            <input v-model="pathInput" aria-label="当前路径" class="mono" placeholder="输入绝对路径后回车">
          </form>
          <button type="button" :disabled="!listing?.parent" @click="browse(listing.parent)">↑ 上一级</button>
        </div>
        <p v-if="browseProblem" class="feedback failure" role="alert">{{ browseProblem }}</p>
        <p v-if="listing?.truncated" class="feedback">只显示前 2000 项，请输入更具体的路径。</p>
        <ul v-if="listing" class="entries">
          <li v-for="entry in listing.entries" :key="entry.path">
            <button type="button" :class="{ active: entry.path === selected }"
              @click="entry.directory ? browse(entry.path) : open(entry.path)">
              <span aria-hidden="true">{{ entry.directory ? '▸' : '·' }}</span>{{ entry.name }}
            </button>
          </li>
          <li v-if="!listing.entries.length" class="muted">空目录</li>
        </ul>
      </section>

      <section class="sheet tree" aria-label="tag 树">
        <div class="toolbar">
          <strong class="mono path-title">{{ selected || '未选择文件' }}</strong>
          <input v-model="search" type="search" aria-label="搜索 tag" placeholder="搜索 tag、关键字或值" :disabled="!inspected">
        </div>
        <div v-if="inspectProblem" class="feedback failure" role="alert">
          {{ inspectProblem.message }}<small v-if="inspectProblem.hint">{{ inspectProblem.hint }}</small>
        </div>
        <div v-if="pending.length || written || writeProblem" class="changes">
          <ul v-if="pending.length">
            <li v-for="change in pending" :key="change.path">
              <span class="mono">{{ change.label }}</span>
              {{ change.value === null ? '删除' : '→ ' + change.value }}
              <button type="button" aria-label="撤销" @click="unstage(change.path)">撤销</button>
            </li>
          </ul>
          <div class="output">
            <label>输出目录<input v-model="outputDir" class="mono" :disabled="inPlace || busy"></label>
            <label class="check"><input v-model="inPlace" type="checkbox" :disabled="busy"> 原地修改（保留 .bak 备份）</label>
            <button v-if="pending.length" class="primary" type="button" :disabled="busy" @click="saveEdits">
              {{ inPlace ? '原地修改并备份' : '写出修改' }}
            </button>
          </div>
          <p v-if="writeProblem" class="feedback failure" role="alert">
            {{ writeProblem.message }}<small v-if="writeProblem.hint">{{ writeProblem.hint }}</small>
          </p>
          <p v-if="written" class="feedback success" role="status">
            已写出 <span class="mono">{{ written.output }}</span>
            <small v-if="written.backup">被替换的文件已备份为 <span class="mono">{{ written.backup }}</span></small>
            <button type="button" @click="openWritten">打开输出文件</button>
          </p>
        </div>
        <div v-if="inspected" class="table-wrap">
          <table class="tags">
            <thead><tr><th>Tag</th><th>关键字</th><th>VR</th><th>值</th><th></th></tr></thead>
            <tbody>
              <tr v-for="row in rows" :key="row.key" :class="{ staged: pendingFor(row.path) }">
                <template v-if="row.kind === 'item'">
                  <td colspan="5" class="item" :style="{ paddingLeft: 16 + row.depth * 14 + 'px' }">{{ row.label }}</td>
                </template>
                <template v-else>
                  <td class="mono" :style="{ paddingLeft: 16 + row.depth * 14 + 'px' }">
                    <button v-if="row.node.items" type="button" class="twisty" :aria-label="collapsed.has(row.path) ? '展开' : '折叠'"
                      @click="toggle(row.path)">{{ collapsed.has(row.path) && !search ? '▸' : '▾' }}</button>{{ row.node.tag }}
                  </td>
                  <td>{{ row.node.keyword || row.node.privateCreator || '' }}</td>
                  <td class="mono">{{ row.node.vr }}</td>
                  <td class="value">
                    <form v-if="editingKey === row.key" class="inline-edit" @submit.prevent="stage(row)">
                      <input v-model="draft" aria-label="新值" autofocus>
                      <button type="submit">暂存</button>
                      <button type="button" @click="editingKey = ''">取消</button>
                    </form>
                    <template v-else>
                      <span v-if="pendingFor(row.path)" class="tag">{{ pendingFor(row.path).value === null ? '待删除' : '待改为 ' + pendingFor(row.path).value }}</span>
                      {{ display(row.node) }}
                    </template>
                  </td>
                  <td class="row-actions">
                    <template v-if="editable(row.node) && editingKey !== row.key">
                      <button type="button" @click="startEdit(row)">编辑</button>
                      <button type="button" @click="stage(row, true)">删除</button>
                    </template>
                  </td>
                </template>
              </tr>
            </tbody>
          </table>
          <p v-if="!rows.length" class="feedback">没有匹配的 tag</p>
        </div>
        <div v-else-if="!inspectProblem" class="empty">
          <span class="empty-mark" aria-hidden="true">⌕</span>
          <strong>{{ selected ? '正在读取文件…' : '在左侧选择一个文件' }}</strong>
        </div>
      </section>

      <aside class="sheet side" aria-label="预览与字符集">
        <div class="panel-heading"><h2>首帧预览</h2></div>
        <div class="panel-body preview">
          <img v-if="inspected && !thumbProblem" :src="thumbUrl" alt="首帧缩略图" @error="explainThumbnail">
          <p v-if="thumbProblem" class="feedback failure">{{ thumbProblem.message }}<small v-if="thumbProblem.hint">{{ thumbProblem.hint }}</small></p>
          <p v-if="!inspected" class="muted">选择文件后显示</p>
        </div>
        <div class="panel-heading"><h2>字符集诊断</h2></div>
        <div v-if="charset" class="panel-body">
          <p>声明：<span class="mono">{{ charset.declared.length ? charset.declared.join('\\') : '未声明' }}</span></p>
          <p class="feedback" :class="charset.verdict === 'OK' || charset.verdict === 'NO_NON_ASCII' ? 'success' : 'failure'">
            {{ charset.messageZh }}
          </p>
          <div v-for="field in charset.fields" :key="field.tag" class="decodings">
            <strong>{{ field.keyword }}</strong>
            <ul>
              <li v-for="(text, code) in field.decodings" :key="code" :class="{ valid: field.validIn.includes(code) }">
                <span class="mono">{{ code }}</span>{{ text }}
              </li>
            </ul>
          </div>
          <form v-if="charset.fields.length" class="fix" @submit.prevent="fixCharset">
            <label>实际编码<select v-model="fixFrom"><option v-for="code in SOURCES" :key="code">{{ code }}</option></select></label>
            <label>写成<select v-model="fixTo"><option v-for="t in TARGETS" :key="t.value" :value="t.value">{{ t.label }}</option></select></label>
            <label v-if="!inPlace">输出目录<input v-model="outputDir" class="mono" :disabled="busy"></label>
            <label class="check"><input v-model="inPlace" type="checkbox" :disabled="busy"> 原地修改（保留 .bak 备份）</label>
            <button class="primary" :disabled="busy">{{ inPlace ? '原地修复并备份' : '修复字符集' }}</button>
          </form>
        </div>
        <p v-else class="panel-body muted">选择文件后显示</p>
      </aside>
    </div>
  </main>
</template>
