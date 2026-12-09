<script setup lang="ts">
/**
 * 通用统计卡片：KPI 单元。
 *
 * 浅色卡片的层次三手段：
 *   1. 左侧 3px 语义色竖条，颜色即语义
 *   2. 右上角同色系柔光 + 图标座，暗示该卡片归属
 *   3. hover 时柔影加深并轻微上浮
 *
 * 数值用 tabular-nums，多张卡片并排时数字不会跳动。
 * 可选的 icon 插槽用于放图标；不传则退化成纯文字卡片（保持向后兼容）。
 */
withDefaults(
  defineProps<{
    title: string
    value: string | number
    suffix?: string
    color?: string
    description?: string
  }>(),
  { color: '#185fa5' },
)
</script>

<template>
  <div class="stat-card" :style="{ '--accent': color }">
    <div class="stat-card__body">
      <div class="stat-card__title">{{ title }}</div>
      <div class="stat-card__value">
        {{ value }}<span v-if="suffix" class="stat-card__suffix">{{ suffix }}</span>
      </div>
      <div v-if="description" class="stat-card__desc">{{ description }}</div>
    </div>
    <div v-if="$slots.icon" class="stat-card__icon">
      <slot name="icon" />
    </div>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.stat-card {
  position: relative;
  overflow: hidden;
  background: $bg-panel;
  border: 1px solid $border-color;
  border-radius: $card-radius;
  padding: 16px 18px 16px 20px;
  box-shadow: $card-shadow;
  transition:
    border-color 0.2s,
    box-shadow 0.2s,
    transform 0.2s;

  /* 左侧语义色竖条 */
  &::before {
    content: '';
    position: absolute;
    left: 0;
    top: 14px;
    bottom: 14px;
    width: 3px;
    border-radius: 0 3px 3px 0;
    background: var(--accent);
  }

  /* 右上角柔光 */
  &::after {
    content: '';
    position: absolute;
    right: -30px;
    top: -40px;
    width: 120px;
    height: 120px;
    border-radius: 50%;
    background: radial-gradient(
      circle,
      color-mix(in srgb, var(--accent) 14%, transparent),
      transparent 70%
    );
    pointer-events: none;
  }

  &:hover {
    border-color: $border-strong;
    box-shadow: $card-shadow-hover;
    transform: translateY(-1px);
  }

  &__body {
    position: relative;
    z-index: 1;
  }

  &__title {
    font-size: 13px;
    color: $text-secondary;
    margin-bottom: 7px;
  }

  &__value {
    font-size: 27px;
    font-weight: 600;
    line-height: 1.15;
    color: var(--accent);
    font-variant-numeric: tabular-nums;
    letter-spacing: -0.4px;
  }

  &__suffix {
    font-size: 14px;
    margin-left: 4px;
    font-weight: 400;
  }

  &__desc {
    margin-top: 7px;
    font-size: 12px;
    color: $text-tertiary;
  }

  &__icon {
    position: absolute;
    right: 16px;
    top: 16px;
    z-index: 1;
    display: flex;
    align-items: center;
    justify-content: center;
    width: 34px;
    height: 34px;
    border-radius: 9px;
    font-size: 17px;
    color: var(--accent);
    background: color-mix(in srgb, var(--accent) 10%, #fff);
    border: 1px solid color-mix(in srgb, var(--accent) 22%, #fff);
  }
}
</style>
