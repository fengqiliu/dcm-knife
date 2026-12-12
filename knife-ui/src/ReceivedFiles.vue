<script setup>
import { computed, ref } from 'vue'
import { inspectFile } from './inspectFile.js'

const props = defineProps({ files: Array })
const page = ref(0)
const size = 10
const visible = computed(() => props.files.slice(page.value * size, (page.value + 1) * size))
</script>

<template>
  <details open>
    <summary>已接收文件（最近 {{ files.length }} 条，最多 200 条）</summary>
    <div class="table-wrap">
      <table class="files">
        <thead><tr><th>接收路径</th><th>实例及传输语法</th><th>写入结果</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="(file, index) in visible" :key="index">
            <td class="mono">{{ file.path }}</td>
            <td class="mono">{{ file.sopInstanceUid }}<small>TS · {{ file.transferSyntaxUid }}</small></td>
            <td>{{ file.duplicate ? '重复，已替换' : '新文件' }}</td>
            <td><button @click="inspectFile(file.path)">检查文件</button></td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-if="files.length > size" class="table-footer">
      <span>第 {{ page + 1 }} / {{ Math.ceil(files.length / size) }} 页</span>
      <div class="actions">
        <button :disabled="!page" @click="page--">上一页</button>
        <button :disabled="(page + 1) * size >= files.length" @click="page++">下一页</button>
      </div>
    </div>
  </details>
</template>
