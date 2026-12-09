package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.waternet.backend.common.mybatis.UuidTypeHandler;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 抢修工单现场影像证据元数据。图片本体放在受保护的本地存储目录中。
 */
@Data
@TableName("repair_order_photo")
public class RepairOrderPhoto {

    @TableId("photo_id")
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID photoId;

    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID orderId;

    private String photoStage;
    private String fileKey;
    private String originalName;
    private String contentType;
    private Long fileSize;
    private Integer width;
    private Integer height;
    private String sha256;
    private String perceptualHash;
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

    @TableLogic
    private Boolean isDelete;
}
