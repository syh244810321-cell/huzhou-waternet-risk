/**
 * 大屏底图相关类型。
 *
 * 说明：这里原本还有 `PipeWebJson` / `PipeNode` / `PipeRun` / `PipeNodeKind` 等类型，
 * 用于描述离线烘焙的 `public/models/3dtiles/pipes_web.json`（503 段 / 504 节点）。
 * 大屏现已改为**直接绘制数据库 `pipe_topology` 的管段**（单分区入库 5 条实管）
 * （几何来自 `pipe_geom`，接口 `/api/gis/overview` 的 `pipeSegments`），
 * 不再加载那份离线数据，故相关类型已删除。
 *
 * 管网数据的类型定义见 `@/types/gis` 的 `GisPipeSegment`。
 */

/**
 * 大屏底图类型。
 *   img  —— 天地图影像底图（看真实楼顶/地表，需要 VITE_TIANDITU_KEY）
 *   vec  —— 天地图矢量底图（看建筑轮廓 + 路网，深色大屏更清晰，同样需要 key）
 *   grid —— 程序化经纬网格（无需 key、完全离线，缺省兜底）
 */
export type BaseMapKind = 'img' | 'vec' | 'grid'
