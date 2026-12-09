package com.waternet.backend.emergency.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.emergency.model.TopologyPipe;
import com.waternet.backend.emergency.service.DemoTopologyBuilder;
import com.waternet.backend.entity.PipeTopology;
import com.waternet.backend.iot.config.IotProperties;
import com.waternet.backend.mapper.PipeDeviceMapper;
import com.waternet.backend.mapper.PipeTopologyMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 演示管网拓扑入库：将 {@link DemoTopologyBuilder} 生成的管段写入 pipe_topology，
 * 供 {@link com.waternet.backend.emergency.service.NetworkTopologyLoader} 优先从数据库加载。
 */
@Slf4j
@Component
@Order(23)
@RequiredArgsConstructor
public class EmergencyTopologySeeder implements CommandLineRunner {

    private final IotProperties iotProperties;
    private final DemoTopologyBuilder demoTopologyBuilder;
    private final PipeTopologyMapper topologyMapper;
    private final PipeDeviceMapper deviceMapper;

    @Override
    public void run(String... args) {
        // 拓扑种子与实时接入无关：IoT 采集默认关闭时仍需保证管网拓扑存在。
        if (!iotProperties.getDemoSeed().isEnabled()) {
            return;
        }

        Long existing = topologyMapper.selectCount(new LambdaQueryWrapper<PipeTopology>()
                .isNotNull(PipeTopology::getNodeStart)
                .isNotNull(PipeTopology::getNodeEnd));
        if (existing != null && existing > 0) {
            return;
        }

        int inserted = 0;
        int skipped = 0;
        for (TopologyPipe pipe : demoTopologyBuilder.build().getPipes().values()) {
            if (!isRegisteredDevice(pipe.getFromNode()) || !isRegisteredDevice(pipe.getToNode())) {
                skipped++;
                continue;
            }
            PipeTopology row = new PipeTopology();
            row.setPipeNo(pipe.getPipeId());
            row.setZoneId(pipe.getZoneId());
            row.setNodeStart(pipe.getFromNode());
            row.setNodeEnd(pipe.getToNode());
            row.setPipeDiameter(pipe.getDiameterMm());
            row.setPipeMaterial("DEMO");
            topologyMapper.insert(row);
            inserted++;
        }
        log.info("单分区演示拓扑已写入 pipe_topology: {} 条管段（跳过虚拟水源管段 {} 条）",
                inserted, skipped);
    }

    /** pipe_topology 外键要求 node_start/node_end 必须存在于 pipe_device */
    private boolean isRegisteredDevice(String nodeId) {
        if (nodeId == null || nodeId.isBlank() || nodeId.toUpperCase().startsWith("SRC-")) {
            return false;
        }
        return deviceMapper.selectById(nodeId) != null;
    }
}
