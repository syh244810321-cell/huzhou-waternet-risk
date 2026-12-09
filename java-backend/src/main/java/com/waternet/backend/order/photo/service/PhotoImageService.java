package com.waternet.backend.order.photo.service;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;

/**
 * 图片解码、尺寸限制与统一 JPEG 重编码，避免直接信任原始扩展名和 MIME。
 */
@Service
public class PhotoImageService {

    private static final int MAX_DIMENSION = 12000;

    public ProcessedImage normalize(byte[] source) {
        try {
            BufferedImage input = ImageIO.read(new ByteArrayInputStream(source));
            if (input == null || input.getWidth() <= 0 || input.getHeight() <= 0) {
                throw new BusinessException(ErrorCode.PHOTO_TYPE_NOT_ALLOWED, "无法识别图片内容，仅支持 JPEG 或 PNG");
            }
            if (input.getWidth() > MAX_DIMENSION || input.getHeight() > MAX_DIMENSION) {
                throw new BusinessException(ErrorCode.PHOTO_TOO_LARGE, "图片尺寸过大，请压缩后重新上传");
            }

            BufferedImage rgb = new BufferedImage(input.getWidth(), input.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = rgb.createGraphics();
            graphics.setColor(java.awt.Color.WHITE);
            graphics.fillRect(0, 0, rgb.getWidth(), rgb.getHeight());
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_SPEED);
            graphics.drawImage(input, 0, 0, null);
            graphics.dispose();

            ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(source.length, 4 * 1024 * 1024));
            writeJpeg(rgb, output);
            return new ProcessedImage(output.toByteArray(), rgb.getWidth(), rgb.getHeight());
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw new BusinessException(ErrorCode.PHOTO_TYPE_NOT_ALLOWED, "图片解码失败，仅支持有效的 JPEG 或 PNG");
        }
    }

    private void writeJpeg(BufferedImage image, ByteArrayOutputStream output) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
        if (!writers.hasNext()) {
            throw new IOException("JPEG writer unavailable");
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream imageOutput = ImageIO.createImageOutputStream(output)) {
            writer.setOutput(imageOutput);
            ImageWriteParam params = writer.getDefaultWriteParam();
            if (params.canWriteCompressed()) {
                params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                params.setCompressionQuality(0.88f);
            }
            writer.write(null, new javax.imageio.IIOImage(image, null, null), params);
        } finally {
            writer.dispose();
        }
    }

    public record ProcessedImage(byte[] bytes, int width, int height) {
    }
}
