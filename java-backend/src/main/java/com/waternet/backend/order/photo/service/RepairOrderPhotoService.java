package com.waternet.backend.order.photo.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.entity.RepairOrderPhoto;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.mapper.RepairOrderPhotoMapper;
import com.waternet.backend.order.photo.dto.response.RepairOrderPhotoResponse;
import com.waternet.backend.order.photo.enums.PhotoStage;
import com.waternet.backend.order.service.RepairOrderQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 工单现场照片业务：权限校验、图片规范化、Python 质检、元数据入库。
 */
@Service
@RequiredArgsConstructor
public class RepairOrderPhotoService {

    private static final long MAX_UPLOAD_BYTES = 8L * 1024 * 1024;

    private final RepairOrderMapper repairOrderMapper;
    private final RepairOrderPhotoMapper photoMapper;
    private final RepairOrderQueryService orderQueryService;
    private final PhotoImageService imageService;
    private final PhotoStorageService storageService;
    private final PhotoAiClient photoAiClient;

    public List<RepairOrderPhotoResponse> list(UUID orderId) {
        orderQueryService.getById(orderId);
        return photoMapper.selectList(new LambdaQueryWrapper<RepairOrderPhoto>()
                        .eq(RepairOrderPhoto::getOrderId, orderId)
                        .orderByAsc(RepairOrderPhoto::getPhotoStage)
                        .orderByAsc(RepairOrderPhoto::getUploadedAt))
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    @Transactional
    public RepairOrderPhotoResponse upload(UUID orderId,
                                           MultipartFile file,
                                           String stageValue,
                                           Double latitude,
                                           Double longitude,
                                           Double locationAccuracyM,
                                           String capturedAt) {
        orderQueryService.getById(orderId);
        if (file == null || file.isEmpty()) {
            throw new BusinessException(ErrorCode.PHOTO_INVALID, "请选择一张照片");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw new BusinessException(ErrorCode.PHOTO_TOO_LARGE, "单张照片不能超过 8MB");
        }

        PhotoStage stage;
        try {
            stage = PhotoStage.parse(stageValue);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.PHOTO_STAGE_INVALID, ex.getMessage());
        }

        byte[] source;
        try {
            source = file.getBytes();
        } catch (Exception ex) {
            throw new BusinessException(ErrorCode.PHOTO_INVALID, "照片读取失败，请重新选择");
        }
        if (!looksLikeSupportedImage(source)) {
            throw new BusinessException(ErrorCode.PHOTO_TYPE_NOT_ALLOWED, "仅支持 JPEG 或 PNG 图片");
        }

        PhotoImageService.ProcessedImage normalized = imageService.normalize(source);
        UUID photoId = UUID.randomUUID();
        PhotoAiClient.InspectionResult inspection = photoAiClient.inspect(
                normalized.bytes(), file.getOriginalFilename());
        String originalSha256 = sha256(source);
        boolean duplicateSha256 = photoMapper.selectCount(new LambdaQueryWrapper<RepairOrderPhoto>()
                .eq(RepairOrderPhoto::getSha256, originalSha256)) > 0;
        boolean duplicatePerceptualHash = inspection.perceptualHash() != null
                && photoMapper.selectCount(new LambdaQueryWrapper<RepairOrderPhoto>()
                .eq(RepairOrderPhoto::getPerceptualHash, inspection.perceptualHash())) > 0;
        List<String> qualityReasons = new ArrayList<>(inspection.reasons());
        String qualityStatus = inspection.qualityStatus();
        if (duplicateSha256 || duplicatePerceptualHash) {
            qualityReasons.add("检测到与历史现场照片相同或高度相似，建议人工复核");
            if (!"REJECT".equals(qualityStatus)) {
                qualityStatus = "WARN";
            }
        }
        String fileKey = storageService.store(orderId, photoId, normalized.bytes());

        RepairOrderPhoto photo = new RepairOrderPhoto();
        photo.setPhotoId(photoId);
        photo.setOrderId(orderId);
        photo.setPhotoStage(stage.name());
        photo.setFileKey(fileKey);
        photo.setOriginalName(safeOriginalName(file.getOriginalFilename()));
        photo.setContentType("image/jpeg");
        photo.setFileSize((long) normalized.bytes().length);
        photo.setWidth(normalized.width());
        photo.setHeight(normalized.height());
        photo.setSha256(originalSha256);
        photo.setPerceptualHash(inspection.perceptualHash());
        photo.setLatitude(validCoordinate(latitude, -90, 90) ? latitude : null);
        photo.setLongitude(validCoordinate(longitude, -180, 180) ? longitude : null);
        photo.setLocationAccuracyM(locationAccuracyM != null && locationAccuracyM >= 0 ? locationAccuracyM : null);
        photo.setCapturedAt(parseCapturedAt(capturedAt));
        photo.setUploadedAt(LocalDateTime.now());
        photo.setUploadedBy(SecurityUtils.currentUserId());
        photo.setQualityStatus(qualityStatus);
        photo.setQualityScore(inspection.qualityScore());
        photo.setBlurScore(inspection.blurScore());
        photo.setBrightnessScore(inspection.brightnessScore());
        photo.setQualityReasons(String.join("；", qualityReasons));
        photo.setModelVersion(inspection.modelVersion());
        photo.setReviewStatus("PENDING");
        photo.setIsDelete(false);
        try {
            photoMapper.insert(photo);
        } catch (RuntimeException ex) {
            storageService.delete(fileKey);
            throw ex;
        }
        return toResponse(photo);
    }

    @Transactional
    public void delete(UUID orderId, UUID photoId) {
        orderQueryService.getById(orderId);
        RepairOrderPhoto photo = loadPhoto(orderId, photoId);
        RepairOrder order = repairOrderMapper.selectById(orderId);
        if (order != null && order.getOrderStatus() != null && order.getOrderStatus() == 2) {
            throw new BusinessException(ErrorCode.PHOTO_DELETE_FORBIDDEN, "工单完成后不能删除现场照片");
        }
        photoMapper.deleteById(photoId);
        storageService.delete(photo.getFileKey());
    }

    public byte[] readContent(UUID orderId, UUID photoId) {
        orderQueryService.getById(orderId);
        return storageService.read(loadPhoto(orderId, photoId).getFileKey());
    }

    public boolean hasValidStage(UUID orderId, PhotoStage stage) {
        return photoMapper.selectCount(new LambdaQueryWrapper<RepairOrderPhoto>()
                .eq(RepairOrderPhoto::getOrderId, orderId)
                .eq(RepairOrderPhoto::getPhotoStage, stage.name())
                .ne(RepairOrderPhoto::getQualityStatus, "REJECT")
                .ne(RepairOrderPhoto::getReviewStatus, "REJECT")) > 0;
    }

    private RepairOrderPhoto loadPhoto(UUID orderId, UUID photoId) {
        RepairOrderPhoto photo = photoMapper.selectOne(new LambdaQueryWrapper<RepairOrderPhoto>()
                .eq(RepairOrderPhoto::getPhotoId, photoId)
                .eq(RepairOrderPhoto::getOrderId, orderId));
        if (photo == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "照片不存在");
        }
        return photo;
    }

    private RepairOrderPhotoResponse toResponse(RepairOrderPhoto photo) {
        PhotoStage stage = PhotoStage.parse(photo.getPhotoStage());
        return RepairOrderPhotoResponse.builder()
                .photoId(photo.getPhotoId())
                .orderId(photo.getOrderId())
                .photoStage(photo.getPhotoStage())
                .photoStageName(stage.getLabel())
                .originalName(photo.getOriginalName())
                .contentType(photo.getContentType())
                .fileSize(photo.getFileSize())
                .width(photo.getWidth())
                .height(photo.getHeight())
                .latitude(photo.getLatitude())
                .longitude(photo.getLongitude())
                .locationAccuracyM(photo.getLocationAccuracyM())
                .capturedAt(photo.getCapturedAt())
                .uploadedAt(photo.getUploadedAt())
                .uploadedBy(photo.getUploadedBy())
                .qualityStatus(photo.getQualityStatus())
                .qualityScore(photo.getQualityScore())
                .blurScore(photo.getBlurScore())
                .brightnessScore(photo.getBrightnessScore())
                .qualityReasons(photo.getQualityReasons())
                .modelVersion(photo.getModelVersion())
                .reviewStatus(photo.getReviewStatus())
                .reviewRemark(photo.getReviewRemark())
                .build();
    }

    private boolean looksLikeSupportedImage(byte[] bytes) {
        if (bytes.length < 8) {
            return false;
        }
        boolean jpeg = (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff;
        boolean png = (bytes[0] & 0xff) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4e
                && bytes[3] == 0x47 && bytes[4] == 0x0d && bytes[5] == 0x0a
                && bytes[6] == 0x1a && bytes[7] == 0x0a;
        return jpeg || png;
    }

    private boolean validCoordinate(Double value, double min, double max) {
        return value != null && !value.isNaN() && !value.isInfinite() && value >= min && value <= max;
    }

    private LocalDateTime parseCapturedAt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).toLocalDateTime();
        } catch (RuntimeException ignored) {
            try {
                return LocalDateTime.parse(value);
            } catch (RuntimeException ignoredAgain) {
                return null;
            }
        }
    }

    private String safeOriginalName(String name) {
        if (name == null || name.isBlank()) {
            return "photo.jpg";
        }
        String safe = name.replaceAll("[\\\\/\\r\\n]", "_");
        return safe.substring(0, Math.min(safe.length(), 160));
    }

    private String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
