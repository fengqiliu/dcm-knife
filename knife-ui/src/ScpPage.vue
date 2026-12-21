<script setup>
import ScpPanel from './ScpPanel.vue'
</script>

<template>
  <main>
    <div class="heading">
      <div>
        <h1>模拟服务</h1>
        <p>仅监听 127.0.0.1，端口填 0 可自动分配。离开页面后服务继续运行，退出 dcmknife ui 时停止。</p>
      </div>
    </div>
    <div class="listeners">
      <ScpPanel kind="store" title="Storage · 模拟 PACS 收图" />
      <ScpPanel kind="mwl" title="MWL · 模拟 RIS 工作列表" />
      <ScpPanel kind="qr" title="QR · 模拟 PACS 查询和获取" />
      <ScpPanel kind="hl7" title="HL7 · 模拟接收消息" />
    </div>
  </main>
</template>

<style scoped>
.listeners { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 460px), 1fr)); gap: 20px; align-items: start; }
</style>
