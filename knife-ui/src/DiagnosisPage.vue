<script setup>
import { onMounted, reactive, ref } from 'vue'
import { query, request } from './api.js'
import DiagnosisReport from './DiagnosisReport.vue'

const base = '/api/diagnosis'
const directions = { INBOUND: '接收', OUTBOUND: '发起' }
const outcomes = { ESTABLISHED: '已建立', REJECTED: '被拒绝', ABORTED: '中止', FAILED: '失败' }
const initial = { from: '', to: '', aet: '', direction: '', outcome: '' }
const filters = reactive({ ...initial })
const result = ref(null)
const detail = ref(null)
const busy = ref(false)
const problem = ref('')
const code = ref('')
const status = ref(null)
let applied = {}

async function load(page = 1, params = filters) {
  busy.value = true
  problem.value = ''
  const snapshot = { ...params }
  try {
    result.value = await request(query(base, { ...snapshot, page }))
    applied = snapshot
  } catch (error) {
    result.value = null
    problem.value = error.message
  } finally {
    busy.value = false
  }
}

function reset() {
  Object.assign(filters, initial)
  load()
}

async function inspect(key) {
  busy.value = true
  problem.value = ''
  try {
    detail.value = await request(query(base + '/detail', { key }))
  } catch (error) {
    problem.value = error.message
  } finally {
    busy.value = false
  }
}

async function lookup() {
  const input = code.value
  try {
    const info = await request(query(base + '/status', { code: input }))
    if (input === code.value) status.value = info
  } catch (error) {
    if (input === code.value) status.value = { messageZh: error.message }
  }
}

onMounted(() => load())
</script>

<template>
  <main class="files-main">
    <div class="heading">
      <div>
        <h1>诊断日志</h1>
        <p>查看本机发起和接收的 DICOM 关联。关联已建立时，仍需核对具体操作的返回状态。</p>
      </div>
    </div>
    <div class="stack">
      <section class="sheet">
        <form class="filters" @submit.prevent="load()">
          <label>起始日期<input v-model="filters.from" type="date"></label>
          <label>结束日期<input v-model="filters.to" type="date"></label>
          <label>AE Title<input v-model.trim="filters.aet" placeholder="本机或对端"></label>
          <label>方向<select v-model="filters.direction">
            <option value="">全部方向</option>
            <option v-for="(label, key) in directions" :key="key" :value="key">{{ label }}</option>
          </select></label>
          <label>关联结果<select v-model="filters.outcome">
            <option value="">全部结果</option>
            <option v-for="(label, key) in outcomes" :key="key" :value="key">{{ label }}</option>
          </select></label>
          <button class="primary" :disabled="busy">{{ busy ? '读取中…' : '查询' }}</button>
          <button type="button" :disabled="busy" @click="reset">重置</button>
        </form>
        <p v-if="problem" class="feedback failure" role="alert">{{ problem }}</p>
        <template v-if="result">
          <p v-if="result.skipped" class="feedback warning">诊断目录中有 {{ result.skipped }} 份报告损坏或不可读，已跳过。</p>
          <div class="table-wrap">
            <table>
              <thead><tr><th>开始时间</th><th>方向</th><th>本机 AE</th><th>对端 AE / 地址</th>
                <th>关联结果</th><th>接受 / 提议 PC</th><th>耗时</th><th>报告</th></tr></thead>
              <tbody>
                <tr v-for="item in result.items" :key="item.key">
                  <td>{{ new Date(item.startedAt).toLocaleString() }}</td>
                  <td>{{ directions[item.direction] }}</td><td>{{ item.local?.aet || '—' }}</td>
                  <td>{{ item.remote?.aet || '—' }}<small>{{ item.remote?.host }}{{ item.remote?.port ? ':' + item.remote.port : '' }}</small></td>
                  <td><b :class="{ ok: item.outcome === 'ESTABLISHED' }">{{ outcomes[item.outcome] }}</b></td>
                  <td>{{ item.accepted }} / {{ item.proposed }}</td><td>{{ item.totalMs }} ms</td>
                  <td><button :disabled="busy" @click="inspect(item.key)">查看详情</button></td>
                </tr>
                <tr v-if="!result.items.length"><td colspan="8" class="empty">没有匹配的关联。可在节点管理中执行 Echo 后重新查询。</td></tr>
              </tbody>
            </table>
          </div>
          <div class="table-footer">
            <span>共 {{ result.total }} 条 · 第 {{ result.page }} 页</span>
            <div class="actions">
              <button :disabled="busy || result.page <= 1" @click="load(result.page - 1, applied)">上一页</button>
              <button :disabled="busy || result.page * result.size >= result.total" @click="load(result.page + 1, applied)">下一页</button>
            </div>
          </div>
        </template>
      </section>
      <section class="sheet">
        <form class="filters" @submit.prevent="lookup">
          <label>DIMSE 状态码<input v-model.trim="code" placeholder="例如 0xA700" required @input="status = null"></label>
          <button>解释状态码</button>
          <p v-if="status" role="status">{{ status.hex }} {{ status.messageZh }} <span class="muted">{{ status.hintZh }}</span></p>
        </form>
      </section>
    </div>
    <DiagnosisReport v-if="detail" :report="detail" :outcome="outcomes[detail.outcome]"
      :direction="directions[detail.direction]" @close="detail = null" />
  </main>
</template>

<style scoped>
.filters { display: flex; align-items: end; flex-wrap: wrap; }
.filters p { align-self: center; }
small { display: block; color: var(--muted); margin-top: 4px; }
td { white-space: nowrap; font-variant-numeric: tabular-nums; }
b { color: #9d2d35; }
.ok { color: #14735b; }
</style>
