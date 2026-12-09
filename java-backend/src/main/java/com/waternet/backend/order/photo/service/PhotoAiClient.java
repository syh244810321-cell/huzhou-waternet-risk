package com.waternet.backend.order.photo.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

/**
 * 调用 Python 图像质检服务。Python 不可用时保留照片并返回 WARN，保证现场上传不丢失。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PhotoAiClient {

    private final ObjectMapper objectMapper;

    @Value("${waternet.photo-ai.base-url:http://127.0.0.1:8092}")
    private String baseUrl;

    @Value("${waternet.photo-ai.timeout-ms:8000}")
    private int timeoutMs;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public InspectionResult inspect(byte[] jpegBytes, String originalName) {
        try {
            PhotoInspectRequest payload = new PhotoInspectRequest(
                    Base64.getEncoder().encodeToString(jpegBytes), originalName);
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl.replaceAll("/$", "") + "/api/photo/inspect"))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("photo AI HTTP " + response.statusCode());
            }
            PhotoInspectResponse result = objectMapper.readValue(response.body(), PhotoInspectResponse.class);
            return new InspectionResult(
                    result.qualityStatus == null ? "WARN" : result.qualityStatus,
                    result.qualityScore,
                    result.width,
                    result.height,
                    result.blurScore,
                    result.brightnessScore,
                    result.perceptualHash,
                    result.reasons == null ? List.of() : result.reasons,
                    result.modelVersion == null ? "photo-quality-v1" : result.modelVersion);
        } catch (Exception ex) {
            log.warn("Python 图片质检不可用，将照片标记为待复核: {}", ex.getMessage());
            return InspectionResult.unavailable();
        }
    }

    public record InspectionResult(
            String qualityStatus,
            Double qualityScore,
            Integer width,
            Integer height,
            Double blurScore,
            Double brightnessScore,
            String perceptualHash,
            List<String> reasons,
            String modelVersion) {

        static InspectionResult unavailable() {
            return new InspectionResult(
                    "WARN", 0.5, null, null, null, null, null,
                    List.of("Python 图像质检服务未连接，建议人工复核"), "unavailable");
        }
    }

    private record PhotoInspectRequest(String imageBase64, String fileName) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private static class PhotoInspectResponse {
        public String qualityStatus;
        public Double qualityScore;
        public Integer width;
        public Integer height;
        public Double blurScore;
        public Double brightnessScore;
        public String perceptualHash;
        public List<String> reasons;
        public String modelVersion;
    }
}
