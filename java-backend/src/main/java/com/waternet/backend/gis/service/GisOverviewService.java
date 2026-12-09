package com.waternet.backend.gis.service;

import com.waternet.backend.emergency.model.NetworkGraph;
import com.waternet.backend.emergency.model.TopologyPipe;
import com.waternet.backend.emergency.service.NetworkTopologyLoader;
import com.waternet.backend.gis.dto.AiLeakPipeDto;
import com.waternet.backend.gis.dto.GisOverviewResponse;
import com.waternet.backend.gis.dto.GisPipeSegmentDto;
import com.waternet.backend.gis.dto.LeakPointDto;
import com.waternet.backend.gis.util.GeoCoordinateResolver;
import com.waternet.backend.mapper.PipeTopologyMapper;
import com.waternet.backend.mapper.dto.PipeGeometryRow;
import com.waternet.backend.zeromq.dto.response.DashboardSnapshotResponse;
import com.waternet.backend.zeromq.service.RealtimeDashboardService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 管网一张图数据聚合：拓扑管段 + 实时遥测 + 漏点定位 + AI 疑似管段 + DMA 漏损热力。
 *
 * <p>管段坐标优先取数据库 {@code pipe_topology.pipe_geom}（由
 * {@link com.waternet.backend.emergency.config.PipeGeometrySeeder} 写入），
 * 该列为空时才回退到 {@link GeoCoordinateResolver} 推算，保证前后端点位一致。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GisOverviewService {

    private final NetworkTopologyLoader topologyLoader;
    private final RealtimeDashboardService dashboardService;
    private final LeakLocalizationService leakLocalizationService;
    private final AiLeakLayerService aiLeakLayerService;
    private final PipeTopologyMapper topologyMapper;

    public GisOverviewResponse overview() {
        NetworkGraph graph = topologyLoader.load(null);
        Map<String, PipeGeometryRow> geometryIndex = loadGeometryIndex();
        DashboardSnapshotResponse snapshot = dashboardService.snapshot();
        List<DashboardSnapshotResponse.DeviceReading> readings = snapshot.getDeviceReadings();
        Map<String, DashboardSnapshotResponse.DeviceReading> readingIndex = readings.stream()
                .collect(Collectors.toMap(DashboardSnapshotResponse.DeviceReading::getDeviceId, r -> r, (a, b) -> b));

        List<GisPipeSegmentDto> segments = new ArrayList<>();
        for (TopologyPipe pipe : graph.getPipes().values()) {
            if (pipe.getFromNode().toUpperCase().startsWith("SRC-")) {
                continue;
            }
            int zoneId = pipe.getZoneId();
            double[] from = null;
            double[] to = null;
            PipeGeometryRow geom = geometryIndex.get(pipe.getPipeId());
            if (geom != null && geom.getFromLng() != null && geom.getToLng() != null) {
                from = new double[]{geom.getFromLng(), geom.getFromLat()};
                to = new double[]{geom.getToLng(), geom.getToLat()};
            }
            if (from == null || to == null) {
                from = GeoCoordinateResolver.resolveNodeCoordinate(zoneId, pipe.getFromNode());
                to = GeoCoordinateResolver.resolveNodeCoordinate(zoneId, pipe.getToNode());
            }
            DashboardSnapshotResponse.DeviceReading fromReading = readingIndex.get(pipe.getFromNode());
            DashboardSnapshotResponse.DeviceReading toReading = readingIndex.get(pipe.getToNode());

            segments.add(GisPipeSegmentDto.builder()
                    .pipeId(pipe.getPipeId())
                    .zoneId(zoneId)
                    .fromNode(pipe.getFromNode())
                    .toNode(pipe.getToNode())
                    .diameterMm(pipe.getDiameterMm())
                    .fromLng(from[0])
                    .fromLat(from[1])
                    .toLng(to[0])
                    .toLat(to[1])
                    .lengthM(geom != null ? geom.getLengthM() : null)
                    .avgFlow(averageFlow(fromReading, toReading))
                    .avgPress(averagePress(fromReading, toReading))
                    .build());
        }

        List<LeakPointDto> leakPoints = leakLocalizationService.locate(readings);
        List<AiLeakPipeDto> aiLeakPipes = stampGeometry(aiLeakLayerService.fromOpenOrders(), segments);

        return GisOverviewResponse.builder()
                .pipeSegments(segments)
                .deviceReadings(readings)
                .leakPoints(leakPoints)
                .aiLeakPipes(aiLeakPipes)
                .build();
    }

    /**
     * 把 AI 候选管段对齐到已绘制管段的坐标上。
     *
     * <p>不重新推算坐标：高亮的红线必须和底图那条管段严丝合缝，否则看图的人会以为
     * 漏点偏在了另一条管段上。拓扑里没有编号匹配的管段（例如算法给了个不存在的段）
     * 就不上图，避免画出一条悬空的线。</p>
     */
    private List<AiLeakPipeDto> stampGeometry(List<AiLeakPipeDto> candidates, List<GisPipeSegmentDto> segments) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        Map<String, GisPipeSegmentDto> segmentIndex = segments.stream()
                .collect(Collectors.toMap(GisPipeSegmentDto::getPipeId, s -> s, (a, b) -> a));

        List<AiLeakPipeDto> stamped = new ArrayList<>();
        for (AiLeakPipeDto candidate : candidates) {
            GisPipeSegmentDto segment = segmentIndex.get(candidate.getPipeNo());
            if (segment == null) {
                log.debug("AI 候选管段在拓扑中不存在，不上图: pipeNo={}", candidate.getPipeNo());
                continue;
            }
            candidate.setFromLng(segment.getFromLng());
            candidate.setFromLat(segment.getFromLat());
            candidate.setToLng(segment.getToLng());
            candidate.setToLat(segment.getToLat());
            if (candidate.getZoneId() == null) {
                candidate.setZoneId(segment.getZoneId());
            }
            stamped.add(candidate);
        }
        return stamped;
    }

    /**
     * 读取 pipe_topology.pipe_geom 的端点坐标，按 pipe_no 建索引。
     *
     * <p>读取失败（例如 PostGIS 未装、geometry 列类型异常）时返回空表，
     * 由 {@link #overview()} 回退到推算坐标，不影响一张图整体可用性。
     */
    private Map<String, PipeGeometryRow> loadGeometryIndex() {
        try {
            List<PipeGeometryRow> rows = topologyMapper.selectGeometries();
            if (rows == null || rows.isEmpty()) {
                log.warn("pipe_topology.pipe_geom 为空，管网坐标回退到推算值");
                return Map.of();
            }
            return rows.stream()
                    .filter(g -> g.getPipeNo() != null)
                    .collect(Collectors.toMap(PipeGeometryRow::getPipeNo, g -> g, (a, b) -> a));
        } catch (Exception ex) {
            log.warn("读取 pipe_topology.pipe_geom 失败，管网坐标回退到推算值: {}", ex.getMessage());
            return Map.of();
        }
    }

    private BigDecimal averageFlow(DashboardSnapshotResponse.DeviceReading a,
                                   DashboardSnapshotResponse.DeviceReading b) {
        return average(a != null ? a.getAvgFlow() : null, b != null ? b.getAvgFlow() : null);
    }

    private BigDecimal averagePress(DashboardSnapshotResponse.DeviceReading a,
                                    DashboardSnapshotResponse.DeviceReading b) {
        return average(a != null ? a.getAvgPress() : null, b != null ? b.getAvgPress() : null);
    }

    private BigDecimal average(BigDecimal v1, BigDecimal v2) {
        if (v1 == null && v2 == null) {
            return null;
        }
        if (v1 == null) {
            return v2;
        }
        if (v2 == null) {
            return v1;
        }
        return v1.add(v2).divide(BigDecimal.valueOf(2), 4, RoundingMode.HALF_UP);
    }
}
