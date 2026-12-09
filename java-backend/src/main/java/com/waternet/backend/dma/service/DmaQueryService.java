package com.waternet.backend.dma.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.dma.dto.response.DmaZoneResponse;
import com.waternet.backend.entity.DmaZone;
import com.waternet.backend.mapper.DmaZoneMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * DMA 分区基础查询服务。
 *
 * <p>职责：
 * <ol>
 *   <li>分区全量列表查询（供前端下拉选择）</li>
 *   <li>分区存在性校验（供其它业务 Service 调用，避免重复查库）</li>
 * </ol>
 * </p>
 */
@Service
@RequiredArgsConstructor
public class DmaQueryService {

    private final DmaZoneMapper zoneMapper;

    /**
     * 查询所有未删除的 DMA 分区列表。
     * <p>MyBatis-Plus 逻辑删除机制会自动过滤 {@code is_delete = true} 的分区，
     * 无需手动添加过滤条件。</p>
     *
     * @return 分区信息列表，按分区 ID 升序
     */
    public List<DmaZoneResponse> listAllZones() {
        return zoneMapper.selectList(new LambdaQueryWrapper<DmaZone>()
                        .orderByAsc(DmaZone::getZoneId))
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    /**
     * 加载指定分区实体，若不存在或已删除则抛出业务异常。
     *
     * @param zoneId 分区 ID
     * @return 有效的分区实体
     * @throws BusinessException {@link ErrorCode#ZONE_NOT_FOUND}
     */
    public DmaZone loadZone(Integer zoneId) {
        DmaZone zone = zoneMapper.selectById(zoneId);
        if (zone == null) {
            throw new BusinessException(ErrorCode.ZONE_NOT_FOUND);
        }
        return zone;
    }

    // ── 私有辅助方法 ─────────────────────────────────────────

    private DmaZoneResponse toResponse(DmaZone zone) {
        return DmaZoneResponse.builder()
                .zoneId(zone.getZoneId())
                .zoneName(zone.getZoneName())
                .zoneCode(zone.getZoneCode())
                .adminUserId(zone.getAdminUserId())
                .zoneRemark(zone.getZoneRemark())
                .build();
    }
}