<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { resetDynamicRoutesFlag, setupDynamicRoutes } from '@/router'
import { flattenMenuPaths } from '@/utils/permission'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const loading = ref(false)
const form = reactive({
  username: 'admin',
  password: '',
})

/**
 * 被后端"请出"时（请求拦截器会带上 ?reason=）给出明确解释，
 * 否则用户只会看到自己莫名其妙跳回登录页。
 */
const sessionNotice = computed(() => {
  const reason = route.query.reason
  if (reason === 'kicked') {
    return '登录状态已失效：该账号可能已在其他设备或标签页登录（本系统为单设备登录，新登录会挤掉旧会话）'
  }
  if (reason === 'expired') return '登录状态已过期，请重新登录'
  return ''
})

/** 左侧品牌区的卖点，纯展示 */
const highlights = [
  { title: '风险监测', desc: '大口径管段压力 · 流量 · 隐患统一感知' },
  { title: '智能评估', desc: '多因子风险模型与分级预警' },
  { title: '决策支持', desc: '抢修处置与调度方案推演' },
]

async function handleLogin() {
  if (!form.username || !form.password) {
    ElMessage.warning('请输入用户名和密码')
    return
  }
  loading.value = true
  try {
    const res = await auth.login(form.username, form.password)
    if (res.mustChangePassword) {
      ElMessage.warning('登录成功，请尽快修改密码')
    } else {
      ElMessage.success('登录成功')
    }
    resetDynamicRoutesFlag()
    setupDynamicRoutes(flattenMenuPaths(auth.menus))
    const redirect = (route.query.redirect as string) || '/dashboard'
    router.push(redirect)
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <!-- 左侧：深海品牌区 -->
    <section class="brand-pane">
      <div class="brand-pane__glow brand-pane__glow--a" />
      <div class="brand-pane__glow brand-pane__glow--b" />

      <div class="brand-pane__inner">
        <div class="brand-mark">
          <span class="brand-mark__badge">
            <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true">
              <path
                d="M12 2.5c3.6 4.2 6.5 7.6 6.5 11a6.5 6.5 0 0 1-13 0c0-3.4 2.9-6.8 6.5-11z"
                fill="currentColor"
              />
            </svg>
          </span>
          <span class="brand-mark__text">
            <strong>大口径管网</strong>
            <em>Risk Assessment &amp; Decision</em>
          </span>
        </div>

        <h1 class="brand-pane__title">大口径供水管网<br />安全风险评估决策系统</h1>
        <p class="brand-pane__sub">从风险识别到处置决策，一屏掌控大口径管网安全</p>

        <ul class="highlights">
          <li v-for="h in highlights" :key="h.title">
            <span class="highlights__dot" />
            <span class="highlights__body">
              <strong>{{ h.title }}</strong>
              <em>{{ h.desc }}</em>
            </span>
          </li>
        </ul>
      </div>

      <!-- 底部水波：三层不同透明度的曲线，做出"深度"层次 -->
      <svg class="brand-pane__wave" viewBox="0 0 1200 180" preserveAspectRatio="none" aria-hidden="true">
        <path
          d="M0 90 C 200 40 320 140 520 100 C 720 60 860 150 1060 110 C 1130 96 1170 84 1200 78 L1200 180 L0 180 Z"
          fill="rgba(55,138,221,0.14)"
        />
        <path
          d="M0 118 C 220 74 340 160 540 126 C 740 92 880 168 1080 132 C 1140 121 1175 112 1200 108 L1200 180 L0 180 Z"
          fill="rgba(55,138,221,0.2)"
        />
        <path
          d="M0 146 C 240 112 360 178 560 152 C 760 126 900 186 1100 158 C 1150 151 1180 146 1200 143 L1200 180 L0 180 Z"
          fill="rgba(55,138,221,0.3)"
        />
      </svg>
    </section>

    <!-- 右侧：登录表单 -->
    <section class="form-pane">
      <div class="login-card">
        <h2 class="login-card__title">欢迎登录</h2>
        <p class="login-card__subtitle">请输入账号信息以进入风险评估决策工作台</p>

        <p v-if="sessionNotice" class="login-notice">{{ sessionNotice }}</p>

        <el-form label-position="top" @submit.prevent="handleLogin">
          <el-form-item label="用户名">
            <el-input v-model="form.username" placeholder="admin" size="large" />
          </el-form-item>
          <el-form-item label="密码">
            <el-input
              v-model="form.password"
              type="password"
              placeholder="请输入密码"
              size="large"
              show-password
              @keyup.enter="handleLogin"
            />
          </el-form-item>
          <el-button
            type="primary"
            size="large"
            class="login-btn"
            :loading="loading"
            @click="handleLogin"
          >
            登 录
          </el-button>
        </el-form>

        <p class="login-tip">首次启动请使用本地配置的管理员密码</p>
      </div>
    </section>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.login-page {
  min-height: 100vh;
  display: flex;
  background: $bg-base;
}

/* ---------- 左侧品牌区 ---------- */
.brand-pane {
  position: relative;
  flex: 1 1 54%;
  min-width: 0;
  overflow: hidden;
  display: flex;
  align-items: center;
  background: linear-gradient(160deg, #06304f 0%, $sidebar-bg 45%, $sidebar-bg-deep 100%);

  &__glow {
    position: absolute;
    border-radius: 50%;
    pointer-events: none;

    &--a {
      width: 520px;
      height: 520px;
      left: -160px;
      top: -180px;
      background: radial-gradient(circle, rgba(55, 138, 221, 0.28), transparent 68%);
    }

    &--b {
      width: 420px;
      height: 420px;
      right: -120px;
      bottom: -140px;
      background: radial-gradient(circle, rgba(93, 202, 165, 0.16), transparent 68%);
    }
  }

  &__inner {
    position: relative;
    z-index: 1;
    padding: 0 clamp(36px, 6vw, 84px);
    max-width: 560px;
  }

  &__title {
    margin: 30px 0 12px;
    font-size: 34px;
    line-height: 1.28;
    font-weight: 600;
    color: #fff;
    letter-spacing: 1px;
  }

  &__sub {
    margin: 0 0 34px;
    font-size: 14px;
    color: rgba(255, 255, 255, 0.62);
  }

  &__wave {
    position: absolute;
    left: 0;
    right: 0;
    bottom: 0;
    width: 100%;
    height: 180px;
    pointer-events: none;
    animation: wave-drift 9s ease-in-out infinite;
  }

  /* 水波缓慢漂移：左右轻移 + 轻微上下，呼应"水"的主题 */
  &__wave {
    @keyframes wave-drift {
      0%,
      100% {
        transform: translateX(0) translateY(0);
      }
      33% {
        transform: translateX(-18px) translateY(4px);
      }
      66% {
        transform: translateX(14px) translateY(-3px);
      }
    }
  }
}

.brand-mark {
  display: flex;
  align-items: center;
  gap: 11px;

  &__badge {
    width: 40px;
    height: 40px;
    border-radius: 12px;
    display: flex;
    align-items: center;
    justify-content: center;
    color: #fff;
    background: linear-gradient(145deg, $primary-hover, $primary-color);
    box-shadow: 0 6px 18px rgba(55, 138, 221, 0.42);
  }

  &__text {
    display: flex;
    flex-direction: column;
    line-height: 1.25;

    strong {
      color: #fff;
      font-size: 17px;
      font-weight: 600;
      letter-spacing: 0.6px;
    }

    em {
      color: rgba(255, 255, 255, 0.44);
      font-size: 10px;
      font-style: normal;
      letter-spacing: 1px;
    }
  }
}

.highlights {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 16px;

  li {
    display: flex;
    align-items: flex-start;
    gap: 12px;
  }

  &__dot {
    flex: 0 0 auto;
    margin-top: 6px;
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: #5dcaa5;
    box-shadow: 0 0 8px rgba(93, 202, 165, 0.8);
  }

  &__body {
    display: flex;
    flex-direction: column;
    line-height: 1.4;

    strong {
      color: rgba(255, 255, 255, 0.94);
      font-size: 14px;
      font-weight: 500;
    }

    em {
      color: rgba(255, 255, 255, 0.5);
      font-size: 12px;
      font-style: normal;
    }
  }
}

/* ---------- 右侧表单区 ---------- */
.form-pane {
  flex: 1 1 46%;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 40px 24px;
  background: $bg-base;
}

/* 表单卡片：在深底上再浮一层，和左侧品牌区形成左右对比 */
.login-card {
  width: 100%;
  max-width: 400px;
  padding: 34px 32px 28px;
  border-radius: 14px;
  background: $bg-panel;
  border: 1px solid $border-color;
  box-shadow:
    0 1px 0 rgba(255, 255, 255, 0.04) inset,
    0 20px 50px rgba(0, 0, 0, 0.4);

  &__title {
    margin: 0 0 6px;
    font-size: 24px;
    font-weight: 600;
    color: $text-primary;
    letter-spacing: 0.4px;
  }

  &__subtitle {
    margin: 0 0 30px;
    font-size: 13px;
    color: $text-secondary;
  }
}

.login-btn {
  width: 100%;
  margin-top: 10px;
  height: 44px;
  font-size: 15px;
  letter-spacing: 4px;
  border-radius: $card-radius-sm;
}

.login-tip {
  margin: 18px 0 0;
  text-align: center;
  font-size: 12px;
  color: $text-tertiary;
}

/* 被顶下线 / 会话失效的提示条：用琥珀色，避免和表单校验的错误红混淆 */
.login-notice {
  margin: 0 0 18px;
  padding: 9px 12px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.6;
  color: #b45309;
  background: rgba(217, 119, 6, 0.12);
  border: 1px solid rgba(217, 119, 6, 0.38);
}

/* 窄屏：隐藏品牌区，只留表单 */
@media (max-width: 860px) {
  .brand-pane {
    display: none;
  }
}
</style>
