package com.waternet.backend.dma.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.dma.dto.response.DmaZoneResponse;
import com.waternet.backend.dma.service.DmaQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * DMA 分区基础查询 REST 接口。
 *
 * <h2>接口清单</h2>
 * <pre>
 * GET  /api/dma/list                 查询所有 DMA 分区列表
 * </pre>
 */
@RestController
@RequestMapping("/api/dma")
@RequiredArgsConstructor
public class DmaController {

    private final DmaQueryService dmaQueryService;

    /**
     * 查询所有未删除的 DMA 分区列表。
     * 用于前端下拉选择框及批量统计遍历。
     */
    @GetMapping("/list")
    @RequirePermission("api:dma:zone-list")
    public ApiResponse<List<DmaZoneResponse>> listZones() {
        return ApiResponse.ok(dmaQueryService.listAllZones());
    }
}