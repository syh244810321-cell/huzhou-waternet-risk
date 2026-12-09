<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import StatPills from '@/components/common/StatPills.vue'
import { fetchLoginLogs } from '@/api/loginLog'
import type { LoginLogResponse } from '@/api/loginLog'

/** 登录日志审计（管理员）—— 统计压成胶囊条 + 成功率占比条 */
const loading = ref(false)
const logs = ref<LoginLogResponse[]>([])

const successCount = computed(() => logs.value.filter((l) => l.success).length)
const failCount = computed(() => logs.value.filter((l) => !l.success).length)
const successPct = computed(() =>
  logs.value.length ? Math.round((successCount.value / logs.value.length) * 100) : 100,
)

const kpiPills = computed(() => [
  { label: '记录条数', value: logs.value.length, color: '#185fa5' },
  { label: '登录成功', value: successCount.value, color: '#16a34a' },
  {
    label: '登录失败',
    value: failCount.value,
    color: failCount.value ? '#dc2626' : '#64748b',
  },
])

async function loadData() {
  loading.value = true
  try {
    logs.value = await fetchLoginLogs(100)
  } finally {
    loading.value = false
  }
}

onMounted(loadData)
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>登录日志</h2>
        <p class="page-desc">最近 100 条登录记录，可用于排查异常登录与账号锁定</p>
      </div>
      <el-button :icon="Refresh" :loading="loading" @click="loadData">刷新</el-button>
    </div>

    <StatPills :pills="kpiPills" />

    <!-- 成功率占比条 -->
    <div class="ratio-card page-card">
      <span class="ratio-card__label">成功率 {{ successPct }}%</span>
      <div class="ratio-card__track">
        <span class="ratio-card__ok" :style="{ width: `${successPct}%` }" />
        <span class="ratio-card__fail" :style="{ width: `${100 - successPct}%` }" />
      </div>
      <span class="ratio-card__hint">{{ failCount ? `${failCount} 条失败记录` : '暂无失败记录' }}</span>
    </div>

    <div class="page-card table-card">
      <el-table v-loading="loading" :data="logs">
        <el-table-column prop="logId" label="ID" width="80" />
        <el-table-column prop="userName" label="用户名" min-width="130">
          <template #default="{ row }">
            <span class="cell-strong">{{ row.userName }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="loginIp" label="登录 IP" width="150">
          <template #default="{ row }">
            <code class="cell-code">{{ row.loginIp }}</code>
          </template>
        </el-table-column>
        <el-table-column prop="loginTime" label="登录时间" width="230">
          <template #default="{ row }">
            <span class="cell-time">{{ row.loginTime }}</span>
          </template>
        </el-table-column>
        <el-table-column label="结果" width="100">
          <template #default="{ row }">
            <span class="status" :class="row.success ? 'status--on' : 'status--off'">
              <span class="status__dot" />{{ row.success ? '成功' : '失败' }}
            </span>
          </template>
        </el-table-column>
        <el-table-column prop="failReason" label="失败原因" min-width="200" show-overflow-tooltip>
          <template #default="{ row }">{{ row.failReason || '—' }}</template>
        </el-table-column>
        <template #empty>
          <el-empty description="暂无登录记录" />
        </template>
      </el-table>
    </div>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.ratio-card {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 12px 18px;
  margin-bottom: 14px;

  &__label {
    flex: 0 0 auto;
    font-size: 13px;
    font-weight: 600;
    color: $text-primary;
  }

  &__track {
    flex: 1;
    display: flex;
    height: 8px;
    border-radius: 4px;
    overflow: hidden;
    background: $bg-inset;
  }

  &__ok {
    background: $success;
    transition: width 0.4s;
  }

  &__fail {
    background: $danger;
    transition: width 0.4s;
  }

  &__hint {
    flex: 0 0 auto;
    font-size: 12px;
    color: $text-tertiary;
  }
}

.table-card {
  padding: 8px 20px 18px;
}

.cell-strong {
  font-weight: 600;
  color: $text-primary;
}

.cell-code {
  font-family: 'Cascadia Mono', Consolas, monospace;
  font-size: 12px;
  color: $text-secondary;
  background: var(--wn-bg-inset);
  border-radius: 4px;
  padding: 1px 6px;
}

/* 时间戳带微秒，等宽 + 不换行，否则会被折成两行把行高撑开 */
.cell-time {
  font-family: 'Cascadia Mono', Consolas, monospace;
  font-size: 12px;
  color: $text-secondary;
  white-space: nowrap;
}

.status {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;

  &__dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
  }

  &--on {
    color: $success;

    .status__dot {
      background: $success;
      box-shadow: 0 0 0 3px rgba(22, 163, 74, 0.14);
    }
  }

  &--off {
    color: $danger;

    .status__dot {
      background: $danger;
    }
  }
}
</style>
