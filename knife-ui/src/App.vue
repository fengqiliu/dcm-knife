<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watchEffect } from 'vue'
import { request, setSession } from './api.js'
import NodesPage from './NodesPage.vue'
import FilesPage from './FilesPage.vue'
import SendPage from './SendPage.vue'
import Hl7Page from './Hl7Page.vue'
import QueryPage from './QueryPage.vue'
import BatchPage from './BatchPage.vue'
import ScpPage from './ScpPage.vue'
import DiagnosisPage from './DiagnosisPage.vue'

const mode = ref(null)
const token = ref('')
const error = ref('')
const pending = ref(false)

function expire() {
  if (mode.value?.remote) {
    mode.value.authenticated = false
    error.value = '会话已过期，请重新登录'
  }
}

async function connect() {
  error.value = ''
  try {
    mode.value = await request('/api/session')
    if (!mode.value.authenticated || !mode.value.remote) setSession(null)
  } catch (e) {
    error.value = e.message
  }
}

async function login() {
  pending.value = true
  try {
    const result = await request('/api/session/login', 'POST', { token: token.value })
    setSession(result.session)
    error.value = ''
    mode.value.authenticated = true
  } catch (e) {
    error.value = e.message
  } finally {
    token.value = ''
    pending.value = false
  }
}

async function logout() {
  try {
    await request('/api/session/logout', 'POST', {})
    error.value = ''
  } catch {
    error.value = '已清除本页登录信息，未确认服务端注销'
  } finally {
    setSession(null)
    mode.value.authenticated = false
  }
}

onMounted(() => {
  window.addEventListener('session-expired', expire)
  connect()
})
onBeforeUnmount(() => window.removeEventListener('session-expired', expire))

const pages = [
  { hash: '#/nodes', title: '节点管理', component: NodesPage },
  { hash: '#/files', title: '文件检查', component: FilesPage },
  { hash: '#/send', title: '发送', component: SendPage },
  { hash: '#/commit', title: '存储承诺', component: SendPage, props: { mode: 'commit' } },
  { hash: '#/mpps', title: 'MPPS', component: SendPage, props: { mode: 'mpps' } },
  { hash: '#/hl7', title: 'HL7', component: Hl7Page },
  { hash: '#/query', title: '查询与获取', component: QueryPage },
  { hash: '#/batch', title: '批处理', component: BatchPage },
  { hash: '#/scp', title: '模拟服务', component: ScpPage },
  { hash: '#/diagnosis', title: '诊断日志', component: DiagnosisPage },
]
const hash = ref(location.hash)
const current = computed(() => pages.find(page => page.hash === hash.value) || pages[0])
const sync = () => { hash.value = location.hash }

onMounted(() => window.addEventListener('hashchange', sync))
onBeforeUnmount(() => window.removeEventListener('hashchange', sync))
watchEffect(() => { document.title = current.value.title + ' · dcmknife' })
</script>

<template>
  <header class="top">
    <div class="brand">
      <span class="brand-mark" aria-hidden="true"><i></i><i></i><i></i></span>
      <span>dcmknife <small>DICOM 对接调试</small></span>
    </div>
    <nav v-if="mode?.authenticated" class="nav" aria-label="页面">
      <a v-for="page in pages" :key="page.hash" :href="page.hash"
        :aria-current="current === page ? 'page' : undefined">{{ page.title }}</a>
    </nav>
    <span v-if="mode?.remote" class="remote">对外监听中 · HTTP 明文</span>
    <span v-else-if="mode" class="local"><i></i> 本机模式</span>
    <button v-if="mode?.remote && mode.authenticated" @click="logout">退出登录</button>
  </header>
  <component v-if="mode?.authenticated" :is="current.component" v-bind="current.props" />
  <main v-else class="login">
    <form v-if="mode" class="sheet" @submit.prevent="login">
      <h2>登录远程调试界面</h2>
      <p>口令和影像通过 HTTP 明文传输，请仅在可信网络中使用。</p>
      <label>访问口令<input v-model="token" type="password" autocomplete="current-password" required></label>
      <button class="primary" :disabled="pending">登录</button>
    </form>
    <p v-if="error" role="alert" class="feedback failure">{{ error }}</p>
    <button v-if="!mode && error" @click="connect">重新连接</button>
  </main>
</template>

<style scoped>
.remote { background: #94310e; padding: 7px 10px; border-radius: 6px; font-weight: bold; white-space: nowrap; }
.login { max-width: 480px; }
.login p { font-size: 14px; line-height: 1.6; }
@media (max-width: 800px) {
  .top { height: auto; flex-wrap: wrap; padding: 12px; }
  .nav { order: 3; width: 100%; margin: 0; }
}
</style>
