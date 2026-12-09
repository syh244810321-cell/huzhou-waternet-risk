package com.waternet.backend.order.photo.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.order.photo.dto.response.RepairOrderPhotoResponse;
import com.waternet.backend.order.photo.service.RepairOrderPhotoService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

/**
 * 工单现场照片接口。内容接口不暴露静态目录，始终经过登录和工单权限校验。
 */
@RestController
@RequestMapping("/api/order/{orderId}/photos")
@RequiredArgsConstructor
public class RepairOrderPhotoController {

    private final RepairOrderPhotoService photoService;

    @GetMapping
    @RequirePermission("api:order:photo-view")
    public ApiResponse<List<RepairOrderPhotoResponse>> list(@PathVariable UUID orderId) {
        return ApiResponse.ok(photoService.list(orderId));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission("api:order:photo-upload")
    public ApiResponse<RepairOrderPhotoResponse> upload(
            @PathVariable UUID orderId,
            @RequestPart("file") MultipartFile file,
            @RequestParam("stage") String stage,
            @RequestParam(value = "latitude", required = false) Double latitude,
            @RequestParam(value = "longitude", required = false) Double longitude,
            @RequestParam(value = "accuracy", required = false) Double accuracy,
            @RequestParam(value = "capturedAt", required = false) String capturedAt) {
        return ApiResponse.ok(photoService.upload(orderId, file, stage, latitude, longitude, accuracy, capturedAt));
    }

    @GetMapping("/{photoId}/content")
    @RequirePermission("api:order:photo-view")
    public ResponseEntity<byte[]> content(@PathVariable UUID orderId, @PathVariable UUID photoId) {
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.noStore())
                .body(photoService.readContent(orderId, photoId));
    }

    @DeleteMapping("/{photoId}")
    @RequirePermission("api:order:photo-delete")
    public ApiResponse<Void> delete(@PathVariable UUID orderId, @PathVariable UUID photoId) {
        photoService.delete(orderId, photoId);
        return ApiResponse.ok();
    }
}
