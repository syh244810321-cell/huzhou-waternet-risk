package com.waternet.backend.gis.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.gis.geometry.PipeGeometryService;
import com.waternet.backend.gis.geometry.dto.PipeCreateRequest;
import com.waternet.backend.gis.geometry.dto.PipeCreateResult;
import com.waternet.backend.gis.geometry.dto.PipeGeometryResetRequest;
import com.waternet.backend.gis.geometry.dto.PipeGeometryRollbackRequest;
import com.waternet.backend.gis.geometry.dto.PipeGeometryUpdateRequest;
import com.waternet.backend.gis.geometry.dto.PipeMergeRequest;
import com.waternet.backend.gis.geometry.dto.PipeSplitRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * P2-5 GIS 几何编辑：拖动顶点、打断、合并、拓扑校验。
 *
 * <p>与 {@code api:gis:overview} 分离，单独使用 {@code api:gis:edit} 控制写权限。</p>
 */
@RestController
@RequestMapping("/api/gis/pipes")
@RequiredArgsConstructor
public class PipeGeometryController {

    private final PipeGeometryService pipeGeometryService;

    /** 单管几何详情（坐标、长度、拓扑连通性、修订历史）。 */
    @GetMapping("/{pipeNo}/geometry")
    @RequirePermission("api:gis:edit")
    public ApiResponse<Map<String, Object>> geometry(@PathVariable String pipeNo) {
        return ApiResponse.ok(pipeGeometryService.detail(pipeNo));
    }

    /** 保存拖动后的整条线。 */
    @PutMapping("/{pipeNo}/geometry")
    @RequirePermission("api:gis:edit")
    public ApiResponse<Map<String, Object>> updateGeometry(@PathVariable String pipeNo,
                                                           @RequestBody PipeGeometryUpdateRequest request) {
        return ApiResponse.ok(pipeGeometryService.updateGeometry(pipeNo, request));
    }

    /** 在指定坐标处打断成两条管段。 */
    @PostMapping("/{pipeNo}/split")
    @RequirePermission("api:gis:edit")
    public ApiResponse<Map<String, Object>> split(@PathVariable String pipeNo,
                                                  @RequestBody PipeSplitRequest request) {
        return ApiResponse.ok(pipeGeometryService.split(pipeNo, request));
    }

    /** 合并两条首尾相接的管段。 */
    @PostMapping("/{pipeNo}/merge")
    @RequirePermission("api:gis:edit")
    public ApiResponse<Map<String, Object>> merge(@PathVariable String pipeNo,
                                                  @RequestBody PipeMergeRequest request) {
        return ApiResponse.ok(pipeGeometryService.merge(pipeNo, request));
    }

    /** 从锚点管段的一端出发新增管道，连续折点拆成多条两点管段。 */
    @PostMapping("/{pipeNo}/create")
    @RequirePermission("api:gis:edit")
    public ApiResponse<PipeCreateResult> create(@PathVariable String pipeNo,
                                                @RequestBody PipeCreateRequest request) {
        return ApiResponse.ok(pipeGeometryService.create(pipeNo, request));
    }

    /** 回退到某条修订记录修改前的几何（回退本身也会写一条修订）。 */
    @PostMapping("/{pipeNo}/rollback")
    @RequirePermission("api:gis:edit")
    public ApiResponse<Map<String, Object>> rollback(@PathVariable String pipeNo,
                                                     @RequestBody PipeGeometryRollbackRequest request) {
        return ApiResponse.ok(pipeGeometryService.rollback(pipeNo, request));
    }

    /** 开发阶段辅助：一键把所有管段几何/管段清单还原到基线快照。 */
    @PostMapping("/reset")
    @RequirePermission("api:gis:edit")
    public ApiResponse<Map<String, Object>> reset(@RequestBody PipeGeometryResetRequest request) {
        return ApiResponse.ok(pipeGeometryService.resetAll(request));
    }
}