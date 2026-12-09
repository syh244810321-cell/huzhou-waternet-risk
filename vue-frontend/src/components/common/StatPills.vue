<script setup lang="ts">
/**
 * StatPills —— 页头指标胶囊条。
 *
 * 把传统「四张 StatCard 横排」压成一条贴在页头下方的紧凑指标带：
 *   [ 设备总数 128 ] [ 在线 120 · 96% ] [ 离线 8 ] [ 待处理工单 3 ]
 * 每个胶囊：小标题 + 数值（可选 v-count-up 动画）+ 可选点击跳转。
 */
export interface StatPill {
  /** 指标名 */
  label: string
  /** 数值（数字或字符串，非数字原样显示） */
  value: string | number
  /** 单位/后缀 */
  suffix?: string
  /** 语义色（留空用主题蓝） */
  color?: string
  /** 点击跳转目标路由（可选） */
  to?: string
}

withDefaults(defineProps<{ pills: StatPill[] }>(), {})
const emit = defineEmits<{ (e: 'click', pill: StatPill): void }>()
</script>

<template>
  <div class="stat-pills">
    <component
      :is="pill.to ? 'button' : 'div'"
      v-for="pill in pills"
      :key="pill.label"
      class="stat-pill"
      :class="{ 'stat-pill--link': !!pill.to }"
      :style="{ '--accent': pill.color || 'var(--wn-primary)' }"
      @click="pill.to ? emit('click', pill) : undefined"
    >
      <span class="stat-pill__label">{{ pill.label }}</span>
      <span class="stat-pill__value" v-count-up="pill.value">
        <span v-if="pill.suffix" class="stat-pill__suffix">{{ pill.suffix }}</span>
      </span>
    </component>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.stat-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 16px;
}

.stat-pill {
  display: inline-flex;
  align-items: baseline;
  gap: 8px;
  padding: 8px 14px;
  background: $bg-panel;
  border: 1px solid $border-color;
  border-radius: 999px;
  box-shadow: $card-shadow;
  font: inherit;
  cursor: default;
  transition: border-color 0.2s, box-shadow 0.2s, transform 0.2s;

  &--link {
    cursor: pointer;

    &:hover {
      border-color: var(--accent);
      box-shadow: $card-shadow-hover;
      transform: translateY(-1px);
    }
  }

  &__label {
    font-size: 12px;
    color: $text-secondary;
    white-space: nowrap;
  }

  &__value {
    font-size: 16px;
    font-weight: 600;
    color: var(--accent);
    font-variant-numeric: tabular-nums;
  }

  &__suffix {
    font-size: 11px;
    margin-left: 2px;
    font-weight: 400;
    color: $text-tertiary;
  }
}
</style>
