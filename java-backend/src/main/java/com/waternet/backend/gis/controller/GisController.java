package com.waternet.backend.gis.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.gis.dto.GisOverviewResponse;
import com.waternet.backend.gis.dto.LeakPointDto;
import com.waternet.backend.gis.service.GisOverviewService;
import com.waternet.backend.gis.service.LeakLocalizationService;
import com.waternet.backend.zeromq.service.RealtimeDashboardService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 管网 GIS 一张图接口。
 */
@RestController
@RequestMapping("/api/gis")
@RequiredArgsConstructor
public class GisController {

    private final GisOverviewService gisOverviewService;
    private final LeakLocalizationService leakLocalizationService;
    private final RealtimeDashboardService dashboardService;

    /** 管网一张图聚合数据（管段 + 设备遥测 + 噪声异常指示 + DMA 热力）。 */
    @GetMapping("/overview")
    @RequirePermission("api:gis:overview")
    public ApiResponse<GisOverviewResponse> overview() {
        return ApiResponse.ok(gisOverviewService.overview());
    }

    /** 噪声仪超阈值异常指示（按坐标重心取点，不是漏点定位）。 */
    @GetMapping("/leak-points")
    @RequirePermission("api:gis:overview")
    public ApiResponse<List<LeakPointDto>> leakPoints() {
        return ApiResponse.ok(leakLocalizationService.locate(dashboardService.snapshot().getDeviceReadings()));
    }
}
