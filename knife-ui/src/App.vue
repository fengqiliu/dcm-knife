<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watchEffect } from 'vue'
import NodesPage from './NodesPage.vue'
import FilesPage from './FilesPage.vue'
import SendPage from './SendPage.vue'
import BatchPage from './BatchPage.vue'
import ScpPage from './ScpPage.vue'

const pages = [
  { hash: '#/nodes', title: '节点管理', component: NodesPage },
  { hash: '#/files', title: '文件检查', component: FilesPage },
  { hash: '#/send', title: '发送', component: SendPage },
  { hash: '#/batch', title: '批处理', component: BatchPage },
  { hash: '#/scp', title: '模拟服务', component: ScpPage },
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
    <nav class="nav" aria-label="页面">
      <a v-for="page in pages" :key="page.hash" :href="page.hash"
        :aria-current="current === page ? 'page' : undefined">{{ page.title }}</a>
    </nav>
    <span class="local"><i></i> 本机模式</span>
  </header>
  <component :is="current.component" />
</template>
