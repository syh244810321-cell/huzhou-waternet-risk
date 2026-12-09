package com.waternet.backend.order.photo.dto.response;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 现场照片元数据响应。图片内容通过受保护的 content 接口读取。
 */
@Data
@Builder
public class RepairOrderPhotoResponse {

    private UUID photoId;
    private UUID orderId;
    private String photoStage;
    private String photoStageName;
    private String originalName;
    private String contentType;
    private Long fileSize;
    private Integer width;
    private Integer height;
    private Double latitude;
    private Double longitude;
    private Double locationAccuracyM;
    private LocalDateTime capturedAt;
    private LocalDateTime uploadedAt;
    private Integer uploadedBy;
    private String qualityStatus;
    private Double qualityScore;
    private Double blurScore;
    private Double brightnessScore;
    private String qualityReasons;
    private String modelVersion;
    private String reviewStatus;
    private String reviewRemark;
}
