package com.waternet.backend.emergency.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.entity.PipeTopology;
import com.waternet.backend.gis.util.GeoCoordinateResolver;
import com.waternet.backend.iot.config.IotProperties;
import com.waternet.backend.mapper.PipeTopologyMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * 管网几何回填：给 {@code pipe_topology.pipe_geom} 写入演示区（湖州水务单分区）的真实 LineString。
 *
 * <p><b>为什么需要这一步</b>：{@link EmergencyTopologySeeder} 只写入连接关系
 * （node_start / node_end / 管径），不写几何，所以 {@code pipe_geom} 一直是 NULL，导致：
 * <ul>
 *   <li>管网一张图只能用 {@code GeoCoordinateResolver} 现推坐标，点位与"真实管网"对不上；</li>
 *   <li>{@code COALESCE(ST_Length(pipe_geom::geography), 100.0)} 永远走兜底值，
 *       每段管都被当成 100 m。</li>
 * </ul>
 *
 * <p>本类按 {@link GeoCoordinateResolver} 的布局（湖州水务单分区，IN 为根的 5 段实管，
 * 含水源→IN 共 6 段）把几何写进数据库，使"管道坐标"成为数据库里的真实数据，
 * 前后端共用同一份坐标。
 *
 * <p>幂等：只要所有管段都已有几何就直接返回，不会覆盖人工调整过的几何。
 */
@Slf4j
@Component
@Order(25)
@RequiredArgsConstructor
public class PipeGeometrySeeder implements CommandLineRunner {

    private final IotProperties iotProperties;
    private final PipeTopologyMapper topologyMapper;

    @Override
    public void run(String... args) {
        // 几何回填与实时接入无关：IoT 采集默认关闭时仍需保证拓扑坐标完整。
        if (!iotProperties.getDemoSeed().isEnabled()) {
            return;
        }

        long missing = topologyMapper.countWithoutGeometry();
        if (missing == 0) {
            log.info("pipe_topology 几何已完整，跳过回填");
            return;
        }

        List<PipeTopology> rows = topologyMapper.selectList(new LambdaQueryWrapper<PipeTopology>()
                .isNotNull(PipeTopology::getNodeStart)
                .isNotNull(PipeTopology::getNodeEnd));

        int updated = 0;
        int skipped = 0;
        for (PipeTopology row : rows) {
            String from = row.getNodeStart();
            String to = row.getNodeEnd();
            if (from == null || to == null || isVirtualSource(from) || isVirtualSource(to)) {
                skipped++;
                continue;
            }
            int zoneId = row.getZoneId() != null ? row.getZoneId() : 1;
            double[] start = GeoCoordinateResolver.resolveNodeCoordinate(zoneId, from);
            double[] end = GeoCoordinateResolver.resolveNodeCoordinate(zoneId, to);
            updated += topologyMapper.updateGeometry(
                    row.getPipeNo(), start[0], start[1], end[0], end[1]);
        }

        log.info("管网几何已写入 pipe_topology.pipe_geom: {} 条管段（跳过虚拟水源管段 {} 条，"
                        + "湖州水务单分区中心 {},{}）",
                updated, skipped,
                GeoCoordinateResolver.resolveZoneCenter(1)[0],
                GeoCoordinateResolver.resolveZoneCenter(1)[1]);
    }

    /** 虚拟水源节点（SRC-*）不是实体设备，没有坐标 */
    private boolean isVirtualSource(String nodeId) {
        return nodeId.toUpperCase(Locale.ROOT).startsWith("SRC-");
    }
}
