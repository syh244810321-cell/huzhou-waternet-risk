package com.waternet.backend.order.photo.service;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * 现场照片文件存储抽象。当前使用本地目录，未来可替换成 MinIO/S3。
 */
@Service
public class PhotoStorageService {

    private final Path root;

    public PhotoStorageService(
            @Value("${waternet.storage.photo-root:../local-runtime/uploads/repair-orders}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    public String store(UUID orderId, UUID photoId, byte[] bytes) {
        Path orderDir = root.resolve(orderId.toString()).normalize();
        if (!orderDir.startsWith(root)) {
            throw new BusinessException(ErrorCode.PHOTO_STORE_FAILED, "照片存储路径非法");
        }
        Path target = orderDir.resolve(photoId + ".jpg").normalize();
        if (!target.startsWith(root)) {
            throw new BusinessException(ErrorCode.PHOTO_STORE_FAILED, "照片存储路径非法");
        }
        try {
            Files.createDirectories(orderDir);
            Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return root.relativize(target).toString().replace('\\', '/');
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.PHOTO_STORE_FAILED, "照片保存失败，请重试");
        }
    }

    public byte[] read(String fileKey) {
        Path target = resolve(fileKey);
        try {
            return Files.readAllBytes(target);
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "照片文件不存在");
        }
    }

    public void delete(String fileKey) {
        Path target = resolve(fileKey);
        try {
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            throw new BusinessException(ErrorCode.PHOTO_STORE_FAILED, "照片文件清理失败");
        }
    }

    private Path resolve(String fileKey) {
        if (fileKey == null || fileKey.isBlank()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "照片文件不存在");
        }
        Path target = root.resolve(fileKey).normalize();
        if (!target.startsWith(root)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "照片路径非法");
        }
        return target;
    }
}
