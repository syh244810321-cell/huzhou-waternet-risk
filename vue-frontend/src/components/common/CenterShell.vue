<script setup lang="ts">
import type { Component } from 'vue'

/**
 * 「中心」页壳：一个菜单入口内放多个子页面，用顶部药丸开关切换。
 * 只负责标题栏 + 切换器 + 内容插槽，子页面保持各自原有布局与操作区。
 */
interface CenterTab {
  key: string
  label: string
  icon: Component
}

defineProps<{
  title: string
  desc?: string
  icon?: Component
  tabs: CenterTab[]
}>()

const active = defineModel<string>({ required: true })
</script>

<template>
  <div class="center-shell">
    <div class="center-nav">
      <div class="center-nav__title">
        <span v-if="icon" class="center-nav__badge">
          <el-icon><component :is="icon" /></el-icon>
        </span>
        <div class="center-nav__text">
          <strong>{{ title }}</strong>
          <em v-if="desc">{{ desc }}</em>
        </div>
      </div>

      <div class="segmented" role="tablist">
        <button
          v-for="tab in tabs"
          :key="tab.key"
          type="button"
          role="tab"
          class="segmented__btn"
          :class="{ 'is-active': tab.key === active }"
          :aria-selected="tab.key === active"
          @click="active = tab.key"
        >
          <el-icon class="segmented__icon"><component :is="tab.icon" /></el-icon>
          <span>{{ tab.label }}</span>
        </button>
      </div>
    </div>

    <div class="center-body">
      <slot />
    </div>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.center-shell {
  min-height: 100%;
}

/* 顶部粘连条：滚动子页面时切换器始终可见 */
.center-nav {
  position: relative;
  top: 0;
  z-index: 6;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px 18px;
  margin: 14px 24px 16px;
  padding: 10px 16px;
  background: $bg-panel;
  border: 1px solid $border-color;
  border-radius: $card-radius;
  box-shadow: $card-shadow;

  &__title {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 0;
  }

  &__badge {
    flex: 0 0 auto;
    width: 30px;
    height: 30px;
    border-radius: 8px;
    display: flex;
    align-items: center;
    justify-content: flex-start;
    max-width: 100%;
    color: #fff;
    background: linear-gradient(145deg, $primary-hover, $primary-color);
    box-shadow: 0 3px 10px rgba(24, 95, 165, 0.28);
  }

  &__text {
    display: flex;
    flex-direction: column;
    line-height: 1.25;
    min-width: 0;

    strong {
      font-size: 15px;
      font-weight: 600;
      letter-spacing: 0.4px;
      color: $text-primary;
    }

    em {
      font-style: normal;
      font-size: 11.5px;
      color: $text-tertiary;
      white-space: normal;
    }
  }
}

/* 药丸式分段开关 */
.segmented {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 4px;
  background: $bg-inset;
  border: 1px solid $border-color;
  border-radius: 10px;
  overflow-x: auto;

  &::-webkit-scrollbar {
    height: 0;
  }

  &__btn {
    flex: 0 0 auto;
    display: flex;
    align-items: center;
    gap: 7px;
    height: 34px;
    padding: 0 16px;
    border: 1px solid transparent;
    border-radius: 7px;
    background: transparent;
    color: $text-secondary;
    font-family: inherit;
    font-size: 14px;
    white-space: nowrap;
    cursor: pointer;
    transition:
      background-color 0.16s,
      color 0.16s,
      box-shadow 0.16s;

    &:hover {
      color: $text-primary;
      background: rgba(24, 95, 165, 0.07);
    }

    &.is-active {
      color: #fff;
      font-weight: 600;
      background: linear-gradient(135deg, $primary-hover, $primary-color);
      box-shadow: 0 3px 10px rgba(24, 95, 165, 0.3);

      &:hover {
        color: #fff;
        background: linear-gradient(135deg, $primary-hover, $primary-color);
      }
    }
  }

  &__icon {
    font-size: 16px;
  }
}

@media (max-width: 760px) {
  .center-nav {
    flex-direction: column;
    align-items: stretch;
  }

  .segmented {
    justify-content: flex-start;
    max-width: 100%;
  }
}
</style>
<style scoped>
.center-body { padding-top: 4px; min-width: 0; }
.center-body :deep(.page-container) { margin-top: 0 !important; }
.segmented__btn:focus-visible { outline: 2px solid var(--wn-primary); outline-offset: 2px; }
</style>
