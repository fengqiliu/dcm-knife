<script setup>
import { computed, onMounted, ref } from 'vue'
import { request as call } from './api.js'

const nodes = ref([])
const query = ref('')
const busy = ref(false)
const loaded = ref(false)
const problem = ref('')
const panelProblem = ref('')
const panel = ref('')
const editing = ref(false)
const form = ref(null)
const target = ref(null)
const diagnosis = ref(null)
const notice = ref('')
const filtered = computed(() => {
  const term = query.value.trim().toLowerCase()
  return nodes.value.filter(node =>
    [node.name, node.aet, node.host, node.description].some(value => value?.toLowerCase().includes(term)))
})
const productionCount = computed(() => nodes.value.filter(node => node.production).length)

function request(path, method = 'GET', data) {
  return call('/api/nodes' + path, method, data)
}

async function refresh() {
  problem.value = ''
  try {
    nodes.value = await request('')
    loaded.value = true
  } catch (error) {
    problem.value = error.message
  }
}

function edit(node) {
  editing.value = Boolean(node)
  form.value = node
    ? { ...node, tls: { enabled: false, insecure: false, ...node.tls } }
    : { name: '', aet: '', host: '', port: 104, description: '', production: false, tls: { enabled: false, insecure: false } }
  panelProblem.value = ''
  notice.value = ''
  panel.value = 'edit'
}

function select(node, action) {
  target.value = node
  diagnosis.value = null
  notice.value = ''
  panelProblem.value = ''
  panel.value = action
}

async function perform(action) {
  busy.value = true
  panelProblem.value = ''
  try {
    await action()
  } catch (error) {
    panelProblem.value = error.message
  } finally {
    busy.value = false
  }
}

function save() {
  return perform(async () => {
    await request('', editing.value ? 'PUT' : 'POST', form.value)
    notice.value = editing.value ? '节点已更新' : '节点已添加'
    panel.value = ''
    await refresh()
  })
}

function remove() {
  return perform(async () => {
    await request('', 'DELETE', { name: target.value.name })
    notice.value = '节点已删除'
    panel.value = ''
    await refresh()
  })
}

function echo(node) {
  select(node, 'echo')
  return perform(async () => {
    diagnosis.value = await request('/echo', 'POST', { name: node.name })
  })
}

onMounted(refresh)
</script>

<template>
  <main>
    <div class="heading">
      <div>
        <h1>节点管理</h1>
        <p>维护 DICOM 对端配置，使用 C‑ECHO 验证连通性。</p>
      </div>
      <button class="primary" type="button" :disabled="busy" @click="edit()">＋ 添加节点</button>
    </div>
    <div class="workspace" :class="{ expanded: panel }">
      <section class="sheet" aria-label="节点列表">
        <div class="toolbar">
          <div><strong>已保存节点</strong><span v-if="loaded" class="count">{{ nodes.length }}</span></div>
          <input v-model="query" type="search" aria-label="搜索节点" placeholder="搜索名称、AE Title 或主机">
        </div>
        <p v-if="notice" class="feedback success" role="status">{{ notice }}</p>
        <p v-if="problem" class="feedback failure" role="alert">{{ problem }} <button @click="refresh">重试</button></p>
        <div v-if="filtered.length" class="table-wrap">
          <table>
            <thead><tr><th>名称</th><th>AE Title</th><th>地址</th><th>用途</th><th>操作</th></tr></thead>
            <tbody>
              <tr v-for="node in filtered" :key="node.name">
                <td><strong>{{ node.name }}</strong><small v-if="node.description">{{ node.description }}</small></td>
                <td class="mono">{{ node.aet }}</td>
                <td class="mono">{{ node.host }}:{{ node.port }}</td>
                <td><span class="tag" :class="{ production: node.production }">{{ node.production ? '生产' : '测试' }}</span>
                  <span v-if="node.tls?.enabled" class="tag" :title="node.tls.insecure ? '不校验对方证书' : '校验对方证书'">{{ node.tls.insecure ? 'TLS 不校验' : 'TLS' }}</span></td>
                <td><div class="actions">
                  <button type="button" :disabled="busy" @click="echo(node)">Echo</button>
                  <button type="button" :disabled="busy" @click="edit(node)">编辑</button>
                  <button type="button" :disabled="busy" @click="select(node, 'delete')">删除</button>
                </div></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else-if="loaded" class="empty">
          <span class="empty-mark" aria-hidden="true">↔</span>
          <strong>{{ query ? '没有匹配的节点' : '还没有节点' }}</strong>
          <p>{{ query ? '试试其他名称、AE Title 或地址。' : '添加一个 PACS、RIS 或设备节点后即可测试连通性。' }}</p>
          <button v-if="!query" type="button" :disabled="busy" @click="edit()">添加节点</button>
        </div>
        <p v-else-if="!problem" class="feedback" role="status">正在读取节点…</p>
        <div v-if="loaded" class="table-footer">显示 {{ filtered.length }} / {{ nodes.length }} 个节点 <span>生产节点 {{ productionCount }}</span></div>
      </section>
      <aside v-if="panel" class="sheet details" :aria-label="panel === 'edit' ? '节点配置' : '节点操作'">
        <div class="panel-heading">
          <h2>{{ panel === 'edit' ? (editing ? '编辑节点' : '添加节点') : panel === 'echo' ? 'C‑ECHO 诊断' : '删除节点' }}</h2>
          <button type="button" aria-label="关闭面板" :disabled="busy" @click="panel = ''">×</button>
        </div>
        <p v-if="panelProblem" class="feedback failure" role="alert">{{ panelProblem }}</p>
        <form v-if="panel === 'edit'" @submit.prevent="save">
          <label>节点名称<input v-model.trim="form.name" :disabled="editing || busy" required></label>
          <label>AE Title<input v-model.trim="form.aet" maxlength="16" :disabled="busy" required></label>
          <div class="address">
            <label>主机<input v-model.trim="form.host" placeholder="主机名或 IPv4" :disabled="busy" required></label>
            <label>端口<input v-model.number="form.port" type="number" min="1" max="65535" :disabled="busy" required></label>
          </div>
          <label>说明<textarea v-model="form.description" rows="2" :disabled="busy"></textarea></label>
          <label class="check"><input v-model="form.production" type="checkbox" :disabled="busy"> 标记为生产节点</label>
          <label class="check"><input v-model="form.tls.enabled" type="checkbox" :disabled="busy" @change="form.tls.enabled || (form.tls.insecure = false)"> 使用 DICOM TLS</label>
          <label v-if="form.tls.enabled" class="check"><input v-model="form.tls.insecure" type="checkbox" :disabled="busy"> 不校验对方证书（仅用于排查）</label>
          <p v-if="form.tls.enabled" class="muted">信任 JDK 根证书和便携目录 config/tls/ca/ 中的证书；对方要求客户端证书时放置 config/tls/client.p12。</p>
          <button class="primary" :disabled="busy">保存节点</button>
        </form>
        <div v-else-if="panel === 'delete'" class="panel-body">
          <p>删除配置中的 <strong>{{ target.name }}</strong>？</p>
          <button class="danger" :disabled="busy" @click="remove">确认删除</button>
        </div>
        <div v-else class="panel-body" aria-live="polite">
          <strong>{{ target.name }}</strong>
          <p class="mono">{{ target.aet }}@{{ target.host }}:{{ target.port }}</p>
          <p v-if="busy">正在进行 DICOM 关联协商…</p>
          <template v-if="diagnosis">
            <p class="feedback" :class="diagnosis.ok ? 'success' : 'failure'">
              {{ diagnosis.ok ? 'C‑ECHO 成功' : diagnosis.error?.message }}
              <span v-if="diagnosis.status">{{ diagnosis.status.hex }}</span>
            </p>
            <p v-if="diagnosis.error?.hint">{{ diagnosis.error.hint }}</p>
            <p v-if="diagnosis.report">关联耗时 {{ diagnosis.report.timings.totalMs }} ms</p>
            <template v-if="diagnosis.report?.tls">
              <p>TLS {{ diagnosis.report.tls.protocol || '握手未完成' }} <span v-if="diagnosis.report.tls.cipherSuite" class="mono">{{ diagnosis.report.tls.cipherSuite }}</span></p>
              <p v-if="diagnosis.report.tls.insecure" class="feedback warning">已跳过证书校验，无法确认对方身份。</p>
              <p v-if="diagnosis.report.tls.peerSubject" class="mono">对方证书 {{ diagnosis.report.tls.peerSubject }}<br>签发者 {{ diagnosis.report.tls.peerIssuer }}<br>有效期至 {{ diagnosis.report.tls.peerNotAfter }}</p>
            </template>
            <ul v-if="diagnosis.report?.presentationContexts.length" class="contexts">
              <li v-for="pc in diagnosis.report.presentationContexts" :key="pc.pcid">
                <strong>{{ pc.abstractSyntaxName }}</strong><small>{{ pc.explanationZh }}</small>
              </li>
            </ul>
          </template>
        </div>
      </aside>
    </div>
  </main>
</template>
