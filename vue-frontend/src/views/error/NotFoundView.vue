<template>
  <div class="error-page">
    <div class="error-card">
      <div class="error-code">404</div>
      <h2>页面不存在</h2>
      <p class="error-desc">你访问的地址可能已被移动或删除，检查一下链接是否正确。</p>
      <div class="error-actions">
        <el-button type="primary" @click="$router.push('/dashboard')">返回首页</el-button>
        <el-button @click="$router.back()">返回上一页</el-button>
      </div>
    </div>

    <!-- 底部水波：和登录页同一套视觉语言 -->
    <svg class="error-wave" viewBox="0 0 1200 160" preserveAspectRatio="none" aria-hidden="true">
      <path
        d="M0 84 C 200 40 320 130 520 96 C 720 62 860 142 1060 106 C 1130 94 1170 84 1200 80 L1200 160 L0 160 Z"
        fill="rgba(55,138,221,0.10)"
      />
      <path
        d="M0 116 C 220 76 340 156 540 124 C 740 92 880 164 1080 130 C 1140 120 1175 112 1200 108 L1200 160 L0 160 Z"
        fill="rgba(55,138,221,0.16)"
      />
    </svg>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.error-page {
  position: relative;
  overflow: hidden;
  min-height: 68vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 40px 24px;
}

.error-card {
  position: relative;
  z-index: 1;
  max-width: 440px;
  text-align: center;

  h2 {
    margin: 0 0 10px;
    font-size: 22px;
    font-weight: 600;
    color: $text-primary;
  }
}

/* 大号状态码：用主色渐变裁切到文字上，比纯色更有分量 */
.error-code {
  font-size: 96px;
  font-weight: 700;
  line-height: 1;
  letter-spacing: -2px;
  background: linear-gradient(150deg, $primary-hover, $primary-color 60%, $primary-active);
  -webkit-background-clip: text;
  background-clip: text;
  color: transparent;
}

.error-desc {
  margin: 0 0 26px;
  font-size: 14px;
  line-height: 1.7;
  color: $text-secondary;
}

.error-actions {
  display: flex;
  justify-content: center;
  gap: 12px;
}

.error-wave {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  width: 100%;
  height: 160px;
  pointer-events: none;
}
</style>
