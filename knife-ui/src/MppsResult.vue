<script setup>
import { computed, ref } from 'vue'
import DiagnosisReport from './DiagnosisReport.vue'

const props = defineProps({ task: { type: Object, required: true } })
const result = computed(() => props.task.result)
const diagnosis = computed(() => props.task.associations[0])
const showDiagnosis = ref(false)
const outcomes = { ESTABLISHED: '已建立', REJECTED: '被拒绝', ABORTED: '中止', FAILED: '失败' }
const accepted = status => status && ['SUCCESS', 'WARNING'].includes(status.category)
const steps = computed(() => {
  const r = result.value
  if (!r) return []
  const list = [{ name: 'N-CREATE', state: 'IN PROGRESS', status: r.create }]
  if (r.requestedStatus !== 'IN PROGRESS') list.push({ name: 'N-SET', state: r.requestedStatus, status: r.set })
  return list
})
</script>

<template>
  <div class="mpps-result">
    <div class="stamp">上报时间 {{ new Date(task.startedAt).toLocaleString() }}</div>
    <p v-if="task.state === 'RUNNING'" class="feedback" role="status">正在检查文件并向 RIS 上报 MPPS…</p>
    <template v-if="result">
      <ol class="steps">
        <li v-for="s in steps" :key="s.name" :class="s.status ? (accepted(s.status) ? 'good' : 'bad') : 'pending'">
          <strong>{{ s.name }}</strong>
          <span class="mono">{{ s.state }}</span>
          <span v-if="s.status"><span class="mono">{{ s.status.hex }}</span> {{ s.status.messageZh }}</span>
          <span v-else class="muted">未发出或未收到响应</span>
          <small v-if="s.status && !accepted(s.status) && s.status.hintZh">{{ s.status.hintZh }}</small>
        </li>
      </ol>
      <p>MPPS UID　<span class="mono">{{ result.sopInstanceUid }}</span></p>
      <p class="meta">
        <span>PPS ID　<span class="mono">{{ result.performedProcedureStepId }}</span></span>
        <span v-if="result.accessionNumber">Accession　<span class="mono">{{ result.accessionNumber }}</span></span>
        <span>{{ result.series }} 个序列 · {{ result.instances }} 个实例</span>
        <span>合并重复 {{ result.duplicates }} 项</span>
        <span>跳过 DICOMDIR {{ result.skippedDicomdir }} 项</span>
      </p>
      <p class="meta">Study Instance UID　<span class="mono">{{ result.studyInstanceUid }}</span></p>
    </template>
    <button v-if="diagnosis" type="button" @click="showDiagnosis = true">查看关联诊断</button>
    <DiagnosisReport v-if="showDiagnosis && diagnosis" :report="diagnosis" direction="发起"
      :outcome="outcomes[diagnosis.outcome]" @close="showDiagnosis = false" />
  </div>
</template>

<style scoped>
.mpps-result { min-width: 0; }
.stamp { font-size: 13px; color: var(--muted); margin-bottom: 10px; }
.mpps-result p { font-size: 14px; overflow-wrap: anywhere; }
.steps { list-style: none; padding: 0; margin: 0 0 12px; display: grid; gap: 8px; }
.steps li { display: flex; flex-wrap: wrap; gap: 4px 14px; align-items: baseline; padding: 10px 12px;
  border-radius: 8px; background: #f6f9fd; font-size: 14px; border-left: 4px solid var(--line); }
.steps li.good { border-left-color: #17674c; }
.steps li.bad { border-left-color: #962b33; }
.steps li.bad strong { color: #962b33; }
.steps small { flex-basis: 100%; color: var(--muted); }
.meta { display: flex; flex-wrap: wrap; gap: 4px 18px; }
</style>
