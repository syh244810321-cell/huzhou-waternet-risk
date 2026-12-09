/**
 * 读数新鲜度判定（**前端侧**）。
 *
 * ## 为什么不能只信后端下发的 `stale` 标志
 *
 * 显示层拿到的读数都是**轮询快照**（大屏 `/screen` 取 `/api/gis/overview` 的
 * `deviceReadings`，15s 一次）。轮询有个天然盲区：**两次请求之间**没有任何东西
 * 在更新 `collectTime`，而"离线"恰恰该在这段静默期里出现 ——
 * 采集一停，最后一次响应里的 `stale:false` 会一直挂着，直到下次轮询回来。
 *
 * 所以显示层的新鲜度**必须由前端按 `collectTime` 自己算**：
 * 只要时间在走，它就能正确变成"离线"，不依赖下一次响应。
 *
 * 后端那个 `stale` 标志仍然有用 —— 它管的是**报警判定**（噪声异常点跳过过期读数），
 * 那部分跑在服务端，不受前端轮询节奏影响。
 *
 * ⚠ 历史沿革（别再照旧注释去 `GisMapView` 找 WS 优先逻辑）：
 * 本版**没有** `/gis/map` 一张图路由，`GisMapView` 不存在。
 * 大屏曾用 `useDashboardWs` 的 WebSocket 快照优先，该链路已整条拆除；
 * WS 现在只剩 `DashboardView` 的「最近预警」在用，且它不消费 `deviceReadings`。
 *
 * ## 阈值
 *
 * 与后端 `waternet.realtime.reading-ttl-seconds`（默认 300）保持一致。
 * 改一边记得改另一边 —— 这是刻意的重复：一个在服务端判报警，一个在浏览器判显示，
 * 两者不能共用一份（前端拿不到后端配置，且轮询失败时前端拿不到任何新数据）。
 */
export const READING_TTL_SECONDS = 300

/**
 * 时间戳版本（底层）：`collectTime` 距今是否超过 TTL。
 *
 * 注意 `collectTime` 是后端 `LocalDateTime` 序列化出来的无时区字符串
 * （形如 `2026-09-21T12:21:59`），`Date.parse` 会按**本地时间**解析 —— 与后端同时区，符合预期。
 *
 * ⚠ 业务代码一般该用 {@link isReadingStale}（收读数对象），不是这个。
 */
export function isCollectTimeStale(
  collectTime: string | null | undefined,
  ttlSeconds: number = READING_TTL_SECONDS,
  now: number = Date.now(),
): boolean {
  if (!collectTime) return false
  const at = Date.parse(collectTime)
  if (Number.isNaN(at)) return false
  return now - at > ttlSeconds * 1000
}

/** 读数的形状（只要这两个字段，不绑定具体 DTO） */
export interface StalenessInput {
  collectTime?: string | null
  stale?: boolean
}

/**
 * 单条读数是否过期：**前端按 collectTime 自算**，或后端已标 `stale`。
 *
 * 两个条件取或：前端自算保证"采集停了也能变离线"（不依赖任何一次推送），
 * 后端标志则在 TTL 配置与前端不一致时兜底。
 */
export function isReadingStale(
  reading: StalenessInput | undefined,
  ttlSeconds: number = READING_TTL_SECONDS,
  now: number = Date.now(),
): boolean {
  if (!reading) return false
  return isCollectTimeStale(reading.collectTime, ttlSeconds, now) || reading.stale === true
}

/**
 * 所有设备读数是否都已过期（= 采集链路整体停摆）。
 *
 * 只在**全部**过期时才判定停摆：个别设备慢一拍不该让整张图变灰。
 * 用于把管段的压力着色压暗成背景 —— 否则管网会继续显示**冻结的压力配色**，
 * 看起来像数据还在流动。
 *
 * 没有任何读数（`seen === 0`）时返回 false：刚启动还没数据 ≠ 采集停了，
 * 那种情况该显示"暂无数据"，不该整屏变灰。
 */
export function allReadingsStale(
  deviceIds: Iterable<string>,
  readings: Map<string, StalenessInput>,
  ttlSeconds: number = READING_TTL_SECONDS,
  now: number = Date.now(),
): boolean {
  let seen = 0
  for (const id of deviceIds) {
    const reading = readings.get(id)
    if (!reading) continue
    seen++
    if (!isReadingStale(reading, ttlSeconds, now)) return false
  }
  return seen > 0
}
