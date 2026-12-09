/**
 * v-count-up 数字滚动动画指令。
 *
 * 用法：<span v-count-up="value" />
 * 值变化时从当前显示值平滑滚动到新值；支持纯数字与「1,234」千分位文本。
 * 非数字内容（如「已连接」）原样显示，不参与动画。
 */

const DURATION = 800
const ease = (t: number) => 1 - Math.pow(1 - t, 3)

interface State {
  current: number
  raf: number
  fmt: boolean
}

const states = new WeakMap<HTMLElement, State>()

function parse(target: string | number): { num: number; fmt: boolean } | null {
  if (typeof target === 'number') return { num: target, fmt: false }
  const cleaned = target.replace(/,/g, '')
  if (cleaned !== '' && Number.isFinite(Number(cleaned))) {
    return { num: Number(cleaned), fmt: target.includes(',') }
  }
  return null
}

function render(el: HTMLElement, num: number, fmt: boolean) {
  el.textContent = fmt ? Math.round(num).toLocaleString('zh-CN') : String(Math.round(num * 100) / 100)
}

export const countUp = {
  mounted(el: HTMLElement, binding: { value: string | number }) {
    const parsed = parse(binding.value)
    if (!parsed) {
      el.textContent = String(binding.value)
      return
    }
    states.set(el, { current: 0, raf: 0, fmt: parsed.fmt })
    render(el, 0, parsed.fmt)
    // 首次挂载从 0 滚到目标
    animate(el, parsed.num)
  },
  updated(el: HTMLElement, binding: { value: string | number }) {
    const state = states.get(el)
    const parsed = parse(binding.value)
    if (!parsed || !state) {
      el.textContent = String(binding.value)
      return
    }
    if (parsed.num === state.current) return
    animate(el, parsed.num)
  },
}

function animate(el: HTMLElement, target: number) {
  const state = states.get(el)
  if (!state) return
  cancelAnimationFrame(state.raf)
  const from = state.current
  const start = performance.now()
  const step = (now: number) => {
    const t = Math.min((now - start) / DURATION, 1)
    const value = from + (target - from) * ease(t)
    state.current = value
    render(el, value, state.fmt)
    if (t < 1) state.raf = requestAnimationFrame(step)
  }
  state.raf = requestAnimationFrame(step)
}
