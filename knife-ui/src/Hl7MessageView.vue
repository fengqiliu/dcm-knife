<script setup>
import { ref } from 'vue'

/** 一条 HL7 消息：编码结论、结构问题和按段列出的字段。 */
const props = defineProps({ message: { type: Object, required: true } })
const verdicts = {
  OK: '编码一致', NO_NON_ASCII: '全是 ASCII', UNDECLARED_NON_ASCII: '没有声明编码', MISMATCH_SUSPECTED: '编码声明与内容不符'
}
const names = { 'ISO_IR 192': 'UTF-8', 'ISO_IR 100': 'Latin-1' }
const suspicious = ['UNDECLARED_NON_ASCII', 'MISMATCH_SUSPECTED'].includes(props.message.charset.verdict)
const compare = ref(suspicious)
</script>

<template>
  <div class="hl7-message">
    <p class="meta">
      <span>类型　<span class="mono">{{ message.type || '缺少' }}</span></span>
      <span>控制 ID　<span class="mono">{{ message.controlId || '缺少' }}</span></span>
      <span>版本　<span class="mono">{{ message.version || '缺少' }}</span></span>
    </p>
    <p class="feedback" :class="suspicious ? 'warning' : 'success'">
      <strong>{{ verdicts[message.charset.verdict] }}</strong>　{{ message.charset.messageZh }}
      <small v-if="suspicious">以下内容按 {{ names[message.charset.used] || message.charset.used }} 解码显示，对方按声明解码时可能乱码。</small>
    </p>
    <details v-if="message.charset.fields.length" :open="compare">
      <summary>各编码的解码结果（{{ message.charset.fields.length }} 个字段）</summary>
      <div class="table-wrap">
        <table class="tags">
          <tbody>
            <template v-for="(f, i) in message.charset.fields" :key="i">
              <tr v-for="(text, code) in f.decodings" :key="code">
                <td class="mono">{{ f.hl7Path }}</td>
                <td>{{ names[code] || code }}{{ f.validIn.includes(code) ? '' : '（无法完整解码）' }}</td>
                <td class="value">{{ text }}</td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>
    </details>
    <p v-for="f in message.findings" :key="f.code" class="feedback failure">{{ f.messageZh }}</p>
    <details v-for="(s, i) in message.segments" :key="i" open>
      <summary><strong class="mono">{{ s.name }}</strong><span v-if="s.index > 1" class="muted"> 第 {{ s.index }} 个</span></summary>
      <div class="table-wrap">
        <table class="tags">
          <tbody>
            <tr v-for="f in s.fields" :key="f.hl7Path">
              <td class="mono path">{{ f.hl7Path }}</td>
              <td class="name">{{ f.name }}</td>
              <td class="value mono">{{ f.value }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </details>
  </div>
</template>

<style scoped>
.meta { display: flex; flex-wrap: wrap; gap: 4px 18px; }
.path { width: 90px; white-space: nowrap; }
.name { width: 170px; }
.value { white-space: pre-wrap; }
summary { cursor: pointer; padding: 6px 0; }
</style>
