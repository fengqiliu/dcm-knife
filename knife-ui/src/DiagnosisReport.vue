<script setup>
import { onMounted, ref } from 'vue'

const props = defineProps({ report: Object, outcome: String, direction: String })
defineEmits(['close'])
const dialog = ref(null)
const stages = { connectMs: '连接', negotiateMs: '协商', operationMs: '操作', releaseMs: '释放', totalMs: '总耗时' }
onMounted(() => dialog.value.showModal())

function endpoint(side) {
  if (!side) return '—'
  return [side.aet, side.host, side.port].filter(value => value != null).join(' · ') || '—'
}

// 摘要只选取协商和耗时字段，避免复制端点、标识、精确时间或日志文本。
function download(full) {
  if (full && !confirm('完整报告可能含 AE、网络地址、设备标识、错误信息和 PDU 日志。确认下载到本机？')) return
  const r = props.report
  const data = full ? r : {
    direction: r.direction, outcome: r.outcome, timings: r.timings,
    proposedMaxPdu: r.proposedMaxPdu, acceptedMaxPdu: r.acceptedMaxPdu,
    presentationContexts: r.presentationContexts.map(({ pcid, result, abstractSyntax, proposedTs, acceptedTs }) =>
      ({ pcid, result, abstractSyntax, proposedTs, acceptedTs })),
  }
  const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = full ? 'association-' + r.id + '.json' : 'association-summary.json'
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
</script>

<template>
  <dialog ref="dialog" aria-label="关联诊断报告" @close="$emit('close')">
    <div class="panel-heading">
      <h2>关联诊断报告 · {{ outcome }}</h2>
      <button @click="dialog.close()">关闭</button>
    </div>
    <div class="panel-body">
      <p>{{ new Date(report.startedAt).toLocaleString() }} · 本机{{ direction }} · {{ report.id }}</p>
      <p>本机 {{ endpoint(report.local) }}　对端 {{ endpoint(report.remote) }}</p>
      <p>最大 PDU（提议 / 接受） {{ report.proposedMaxPdu ?? '—' }} / {{ report.acceptedMaxPdu ?? '—' }} 字节</p>
      <p>对端实现 {{ report.remoteImplClassUid || '—' }} · {{ report.remoteImplVersionName || '—' }}</p>
      <template v-if="report.tls">
        <p>TLS {{ report.tls.protocol || '握手未完成' }} <span v-if="report.tls.cipherSuite" class="mono">{{ report.tls.cipherSuite }}</span><strong v-if="report.tls.insecure" style="color: #962b33">　已跳过证书校验</strong></p>
        <p v-if="report.tls.peerSubject">对方证书 <span class="mono">{{ report.tls.peerSubject }}</span>　签发者 <span class="mono">{{ report.tls.peerIssuer }}</span>　有效期至 {{ report.tls.peerNotAfter }}</p>
      </template>
      <div class="times">
        <div v-for="(label, field) in stages" :key="field">
          {{ label }} <strong>{{ report.timings[field] == null ? '—' : report.timings[field] + ' ms' }}</strong>
        </div>
      </div>
      <p v-if="report.error" class="feedback failure">{{ report.error.code }} · {{ report.error.message }}
        <small>{{ report.error.hint }}</small>
      </p>
      <h3>表示上下文协商（{{ report.presentationContexts.length }}）</h3>
      <div v-if="report.presentationContexts.length" class="table-wrap">
        <table>
          <thead><tr><th>PC ID</th><th>SOP 类</th><th>提议传输语法</th><th>接受传输语法</th><th>协商结果</th></tr></thead>
          <tbody>
            <tr v-for="pc in report.presentationContexts" :key="pc.pcid">
              <td>{{ pc.pcid }}</td><td>{{ pc.abstractSyntaxName }}<br>{{ pc.abstractSyntax }}</td>
              <td>{{ pc.proposedTs?.join('、') || '—' }}</td><td>{{ pc.acceptedTs || '—' }}</td>
              <td>{{ pc.result }}<br>{{ pc.explanationZh }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else>本次关联没有记录表示上下文。</p>
      <details v-if="report.pduLog.length">
        <summary>PDU 日志（{{ report.pduLog.length }}）</summary>
        <pre>{{ report.pduLog.join('\n') }}</pre>
      </details>
      <p v-else>本次关联未记录 PDU 日志。</p>
      <p>摘要保留耗时、协商结果与语法 UID。对外分享前请核对私有 UID 等信息。</p>
      <div class="actions">
        <button class="primary" @click="download(false)">导出摘要 JSON</button>
        <button @click="download(true)">导出完整 JSON</button>
      </div>
    </div>
  </dialog>
</template>

<style scoped>
dialog { width: min(1100px, 95vw); border: 0; padding: 0; border-radius: 12px; color: inherit; overflow-wrap: anywhere; }
dialog::backdrop { background: #112f5080; }
.panel-heading { position: sticky; top: 0; background: white; }
.panel-body { font-size: 14px; }
.times { display: flex; flex-wrap: wrap; gap: 20px; margin: 16px 0; padding: 14px; background: #f1f6fc; }
td { vertical-align: top; min-width: 145px; }
td:first-child { min-width: 60px; }
details { margin: 16px 0; }
summary { cursor: pointer; color: var(--blue); }
pre { white-space: pre-wrap; }
</style>
