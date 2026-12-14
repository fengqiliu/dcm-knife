<script setup>
import { computed, ref } from 'vue'
import DiagnosisReport from './DiagnosisReport.vue'

const props = defineProps({ task: { type: Object, required: true } })
const result = computed(() => props.task.result)
const report = computed(() => result.value?.report)
const diagnosis = computed(() => props.task.associations[0])
const showDiagnosis = ref(false)
const outcomes = { ESTABLISHED: '已建立', REJECTED: '被拒绝', ABORTED: '中止', FAILED: '失败' }
const filter = ref('')
const failures = computed(() => (report.value?.failures || []).filter(item =>
  item.sopInstanceUid.includes(filter.value.trim())))
const hex = value => '0x' + value.toString(16).toUpperCase().padStart(4, '0')
</script>

<template>
  <div class="commit-result">
    <div class="stamp">请求时间 {{ new Date(task.startedAt).toLocaleString() }}</div>
    <p v-if="task.state === 'RUNNING'" class="feedback" role="status">
      {{ result ? (result.listenPort ? 'PACS 已受理请求，正在等待原关联或回连端口 ' + result.listenPort + ' 的回报。' : 'PACS 已受理请求，正在等待原关联回报。') : '正在检查文件并向 PACS 请求存储承诺…' }}
      <small>停止只会中止本次等待，PACS 可能继续处理已受理的请求。</small>
    </p>
    <div v-else-if="report" class="totals">
      <div>请求实例<strong>{{ result.requested }}</strong></div>
      <div class="good">承诺成功<strong>{{ report.succeeded }}</strong></div>
      <div :class="{ bad: report.failed }">承诺失败<strong>{{ report.failed }}</strong></div>
    </div>
    <p v-else class="feedback warning">未取得有效回报，承诺结果未知。请保留本地影像并核对 PACS 日志。</p>
    <template v-if="result">
      <p>交易 UID　<span class="mono">{{ result.transactionUid }}</span></p>
      <p class="meta">
        <span v-if="result.actionStatus">N-ACTION　<span class="mono">{{ result.actionStatus }}</span></span>
        <span v-if="result.reportVia">经{{ result.reportVia === 'new' ? '另开关联' : '原关联' }}回报<template v-if="result.reportFrom">（<span class="mono">{{ result.reportFrom }}</span>）</template></span>
        <span v-else-if="result.listenPort">回连端口 {{ result.listenPort }}</span>
        <span v-if="!report">请求 {{ result.requested }} 个实例</span>
        <span>合并重复 {{ result.duplicates }} 项</span>
        <span>跳过 DICOMDIR {{ result.skippedDicomdir }} 项</span>
      </p>
    </template>
    <div v-if="report?.failed" class="details">
      <label>失败实例（{{ report.failures.length }} / {{ report.failed }}）
        <input v-model="filter" type="search" placeholder="按 SOP Instance UID 筛选">
      </label>
      <p v-if="report.failed > report.failures.length">仅保留前 {{ report.failures.length }} 条失败明细。</p>
      <div class="table-wrap">
        <table class="files">
          <thead><tr><th>SOP Instance UID</th><th>原因码</th><th>排查建议</th></tr></thead>
          <tbody>
            <tr v-for="item of failures" :key="item.sopInstanceUid">
              <td class="mono">{{ item.sopInstanceUid }}</td>
              <td class="mono">{{ hex(item.reason) }}</td>
              <td>{{ item.reasonText }}</td>
            </tr>
            <tr v-if="!failures.length"><td colspan="3">没有匹配的失败实例</td></tr>
          </tbody>
        </table>
      </div>
    </div>
    <button v-if="diagnosis" type="button" @click="showDiagnosis = true">查看关联诊断</button>
    <DiagnosisReport v-if="showDiagnosis && diagnosis" :report="diagnosis" direction="发起"
      :outcome="outcomes[diagnosis.outcome]" @close="showDiagnosis = false" />
  </div>
</template>

<style scoped>
.commit-result { min-width: 0; }
.stamp { font-size: 13px; color: var(--muted); margin-bottom: 10px; }
.commit-result p { font-size: 14px; }
.commit-result .warning { color: #854600; }
.totals { display: grid; grid-template-columns: repeat(3, 1fr); padding: 12px 0; background: #f6f9fd; border-radius: 8px; }
.totals div { text-align: center; font-size: 13px; }
.totals div + div { border-left: 1px solid var(--line); }
.totals strong { display: block; font-size: 24px; margin-top: 3px; font-variant-numeric: tabular-nums; }
.good { color: #17674c; }
.bad { color: #962b33; }
.meta { display: flex; flex-wrap: wrap; gap: 4px 18px; }
.details { margin-top: 14px; }
.table-wrap { max-height: 320px; overflow: auto; margin-top: 10px; }
th { position: sticky; top: 0; padding: 8px 10px; }
td:nth-child(2) { white-space: nowrap; color: #962b33; }
td:first-child { width: 45%; }
</style>
