<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { request } from './api.js'
import DiagnosisReport from './DiagnosisReport.vue'
import CommitResult from './CommitResult.vue'
import Hl7Result from './Hl7Result.vue'
import MppsResult from './MppsResult.vue'
import ReceivedFiles from './ReceivedFiles.vue'
import RetrieveProgress from './RetrieveProgress.vue'

const report = ref(null)
const outcomes = { ESTABLISHED: '已建立', REJECTED: '被拒绝', ABORTED: '中止', FAILED: '失败' }

/** 显示一个后台任务：每 500 ms 轮询快照，结束后停止轮询。 */
const props = defineProps({ taskId: { type: String, required: true }, busy: { type: Boolean, default: false } })
const emit = defineEmits(['resume', 'finished', 'select'])

const STATES = { RUNNING: '运行中', SUCCEEDED: '已完成', FAILED: '失败', STOPPED: '已停止' }
const RESULTS = { SUCCESS: '成功', WARNING: '警告', FAILED: '失败', NOT_SENT: '未发送', SKIPPED: '跳过' }
// 这几种任务有自己的结果组件，不显示通用的进度和汇总
const OWN_RESULT = ['commit', 'mpps', 'hl7']
const task = ref(null)
const problem = ref('')
const stopping = ref(false)
let timer = null
let disposed = false

const running = computed(() => task.value?.state === 'RUNNING')
const stateLabel = computed(() => {
  const t = task.value
  if (t?.kind === 'commit' && t.failed && t.failed < t.done) return '部分失败'
  return STATES[t?.state]
})
const percent = computed(() => {
  const t = task.value
  if (!t?.total) return null
  return Math.min(100, Math.round((t.done / t.total) * 100))
})
const summary = computed(() => {
  const r = task.value?.result
  if (!r) return null
  return r.summary || r
})

async function poll() {
  clearTimeout(timer)
  const id = props.taskId
  try {
    const snapshot = await request('/api/tasks/' + encodeURIComponent(id))
    if (disposed || id !== props.taskId) return
    task.value = snapshot
    problem.value = ''
    if (snapshot.state === 'RUNNING') timer = setTimeout(poll, 500)
    else emit('finished', snapshot)
  } catch (error) {
    problem.value = error.message
  }
}

async function stop() {
  stopping.value = true
  try {
    task.value = await request(`/api/tasks/${encodeURIComponent(props.taskId)}/stop`, 'POST', {})
  } catch (error) {
    problem.value = error.message
  } finally {
    stopping.value = false
  }
}

function fileName(path) {
  return String(path || '').split(/[\\/]/).pop()
}

watch(() => props.taskId, () => { task.value = null; poll() }, { immediate: true })
onBeforeUnmount(() => {
  disposed = true
  clearTimeout(timer)
})
</script>

<template>
  <section class="sheet task" aria-live="polite">
    <div class="panel-heading">
      <h2>{{ task?.title || '正在读取任务…' }}</h2>
      <span v-if="task" class="tag" :class="'state-' + task.state.toLowerCase()">{{ stateLabel }}</span>
    </div>
    <p v-if="problem" class="feedback failure" role="alert">{{ problem }}</p>
    <div v-if="task" class="panel-body">
      <CommitResult v-if="task.kind === 'commit'" :task="task" />
      <MppsResult v-else-if="task.kind === 'mpps'" :task="task" />
      <Hl7Result v-else-if="task.kind === 'hl7'" :task="task" />
      <div v-else class="progress" role="progressbar" :aria-valuenow="percent ?? undefined" aria-valuemin="0" aria-valuemax="100">
        <i :style="{ width: (percent ?? (running ? 30 : 100)) + '%' }" :class="{ indeterminate: percent === null && running }"></i>
      </div>
      <p v-if="!OWN_RESULT.includes(task.kind)" class="counts">
        已处理 <strong>{{ task.done }}</strong><template v-if="task.total"> / {{ task.total }}</template>
        <span v-if="task.failed" class="bad">失败 {{ task.failed }}</span>
        <span v-if="percent !== null">{{ percent }}%</span>
      </p>
      <RetrieveProgress v-if="task.transfer" :key="task.id" :task="task" @select="id => emit('select', id)" />
      <button v-if="running" class="danger" type="button" :disabled="stopping || task.transfer?.stopRequested" @click="stop">{{ task.transfer ? '取消当前获取并停止批次' : task.kind === 'commit' ? '停止等待' : task.kind === 'mpps' ? '停止上报' : '停止' }}</button>

      <p v-if="task.error && !(OWN_RESULT.includes(task.kind) && task.state === 'STOPPED') && !(task.kind === 'hl7' && task.result)" class="feedback failure" role="alert">{{ task.error.message }}<small v-if="task.error.hint">{{ task.error.hint }}</small></p>
      <div v-if="summary && !OWN_RESULT.includes(task.kind)" class="result">
        <template v-if="['move', 'get'].includes(task.kind)">
          <details v-for="item in summary" :key="item.row" open>
            <summary>第 {{ item.row + 1 }} 条 · {{ item.state === 'CANCELLED' ? '已取消' : STATES[item.state] }} · {{ (item.elapsedMs / 1000).toFixed(1) }} 秒 · {{ item.response.finalStatus?.hex || '无最终响应' }} {{ item.response.finalStatus?.messageZh }}</summary>
            <p v-for="(value, name) in item.keys" :key="name" class="mono">{{ name }} · {{ value }}</p>
            <p>子操作完成 {{ item.response.completed }} · 失败 {{ item.response.failed }} · 警告 {{ item.response.warning }} · 剩余 {{ item.response.remaining }}</p>
            <p v-if="task.kind === 'get'">实际接收 {{ item.received }} 个文件 · 重复替换 {{ item.duplicates }} 个</p>
            <p v-if="task.kind === 'get' && item.received < item.response.completed" class="feedback failure">实际收图数少于对方报告的完成数，请检查接收目录与对端日志。</p>
            <p v-if="item.response.error" class="feedback failure">{{ item.response.error.message }}<small>{{ item.response.error.hint }}</small></p>
            <p v-if="!item.response.error && item.response.finalStatus?.hintZh">{{ item.response.finalStatus.hintZh }}</p>
            <p v-if="item.response.failedSopInstanceUids.length">失败实例 {{ item.response.failedSopInstanceUids.join('、') }}</p>
            <button v-if="item.response.report" @click="report = item.response.report">查看获取诊断</button>
          </details>
          <DiagnosisReport v-if="report" :report="report" direction="发起" :outcome="outcomes[report.outcome]" @close="report = null" />
        </template>
        <template v-else-if="task.kind === 'store'">
          <p>成功 {{ summary.succeeded }} · 警告 {{ summary.warnings }} · 失败 {{ summary.failed }} · 未发送 {{ summary.notSent }} · 跳过 {{ summary.skipped }}<span class="muted"> · 用时 {{ (summary.durationMs / 1000).toFixed(1) }} 秒</span></p>
          <p>任务号 <span class="mono">{{ summary.jobId }}</span><small class="muted">命令行可用 dcmknife store &lt;节点&gt; --resume {{ summary.jobId }} 继续</small></p>
          <button v-if="!running && summary.notSent + summary.failed > 0" type="button" class="primary"
            :disabled="busy" @click="emit('resume', summary)">继续发送未完成的文件（目标 {{ summary.node?.name || summary.node?.aet }}）</button>
        </template>
        <template v-else>
          <p>成功 {{ summary.succeeded }} · 跳过 {{ summary.skipped }} · 失败 {{ summary.failed }}<span class="muted"> · 用时 {{ (summary.durationMs / 1000).toFixed(1) }} 秒</span></p>
          <p v-if="task.result.mappingFile" class="feedback warning">
            映射表：<span class="mono">{{ task.result.mappingFile }}</span>
            <small>映射表含原始患者信息，请妥善保管，不要随脱敏数据一起外发。</small>
          </p>
        </template>
      </div>

      <details v-if="task.failures.length" open>
        <summary>失败与跳过（{{ task.failures.length }}{{ task.failures.length >= 1000 ? '，只显示前 1000 条' : '' }}）</summary>
        <table class="files">
          <tbody>
            <tr v-for="(f, i) in task.failures" :key="i">
              <td class="mono" :title="f.path">{{ f.sopInstanceUid || fileName(f.path) }}</td>
              <td>{{ RESULTS[f.result] || f.code }}</td>
              <td>{{ f.messageZh || f.message }}<span v-if="f.status" class="mono"> {{ f.status }}</span></td>
            </tr>
          </tbody>
        </table>
      </details>
      <ReceivedFiles v-if="task.kind === 'get' && task.recent.length" :key="task.id" :files="task.recent" />
      <details v-else-if="task.recent.length">
        <summary>最近处理的文件（最多 200 条）</summary>
        <table class="files">
          <tbody>
            <tr v-for="(f, i) in task.recent" :key="i">
              <td class="mono" :title="f.path">{{ f.sopInstanceUid || fileName(f.path) }}</td>
              <td>{{ f.result ? RESULTS[f.result] || f.result : '已写出' }}</td>
              <td class="mono" :title="f.output">{{ f.output || f.status || '' }}<small v-if="f.backup">已备份 {{ f.backup }}</small></td>
            </tr>
          </tbody>
        </table>
      </details>
      <details v-if="!OWN_RESULT.includes(task.kind) && task.associations.length">
        <summary>关联诊断（最近 {{ task.associations.length }} 份）</summary>
        <ul class="contexts">
          <li v-for="a in task.associations" :key="a.id">
            <strong>{{ a.remote?.aet }}@{{ a.remote?.host }}:{{ a.remote?.port }}</strong> {{ a.outcome }}
            <small v-if="a.error">{{ a.error.message }}</small>
            <small v-for="pc in a.presentationContexts" :key="pc.pcid">{{ pc.abstractSyntaxName }}：{{ pc.explanationZh || pc.result }}</small>
          </li>
        </ul>
      </details>
    </div>
  </section>
</template>
