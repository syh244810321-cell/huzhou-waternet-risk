import { ref, onUnmounted } from 'vue'
import type { DashboardSnapshotResponse } from '@/types/zmq'
import { fetchDashboardSnapshot } from '@/api/zmq'

/**
 * 实时看板 WebSocket + HTTP 轮询组合式函数。
 *
 * 优先连接 /ws/dashboard 接收推送；连接失败时降级为 5 秒 HTTP 轮询。
 */
export function useDashboardWs() {
  const snapshot = ref<DashboardSnapshotResponse | null>(null)
  const connected = ref(false)
  const usePolling = ref(false)

  let ws: WebSocket | null = null
  let pollTimer: ReturnType<typeof setInterval> | null = null

  async function loadSnapshot() {
    try {
      snapshot.value = await fetchDashboardSnapshot()
    } catch {
      // 静默失败，看板区域展示空态
    }
  }

  function startPolling() {
    usePolling.value = true
    loadSnapshot()
    pollTimer = setInterval(loadSnapshot, 5000)
  }

  function connect() {
    const protocol = window.location.protocol === 'https:' ? 'wss' : 'ws'
    const url = `${protocol}://${window.location.host}/ws/dashboard`

    try {
      ws = new WebSocket(url)
    } catch {
      startPolling()
      return
    }

    ws.onopen = () => {
      connected.value = true
      usePolling.value = false
    }

    ws.onmessage = (event) => {
      try {
        snapshot.value = JSON.parse(event.data) as DashboardSnapshotResponse
      } catch {
        // 忽略非法 JSON
      }
    }

    ws.onerror = () => {
      connected.value = false
      ws?.close()
      startPolling()
    }

    ws.onclose = () => {
      connected.value = false
      if (!usePolling.value) {
        startPolling()
      }
    }
  }

  function disconnect() {
    ws?.close()
    ws = null
    if (pollTimer) {
      clearInterval(pollTimer)
      pollTimer = null
    }
    connected.value = false
  }

  connect()

  onUnmounted(disconnect)

  return { snapshot, connected, usePolling, reload: loadSnapshot }
}
