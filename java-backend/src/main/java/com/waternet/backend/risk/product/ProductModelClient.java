package com.waternet.backend.risk.product;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.common.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ProductModelClient {
  private final ObjectMapper mapper;
  private final String url, token;

  public ProductModelClient(
      ObjectMapper mapper,
      @Value("${waternet.product.model-url:http://127.0.0.1:18090}") String url,
      @Value("${waternet.product.model-token:}") String token) {
    this.mapper = mapper;
    this.url = url;
    this.token = token;
  }

  public byte[] encode(Map<String,Object> payload) throws com.fasterxml.jackson.core.JsonProcessingException {
    return mapper.copy().setDefaultPropertyInclusion(com.fasterxml.jackson.annotation.JsonInclude.Value.construct(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS,com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)).writer(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(payload);
  }

  @SuppressWarnings("unchecked")
  public Map<String, Object> call(String path, Map<String, Object> payload) {
    try {
      if (token.isBlank()) throw new IllegalStateException();
      byte[] body = encode(payload);
      var req =
          HttpRequest.newBuilder(URI.create(url + path))
              .timeout(Duration.ofSeconds(90))
              .header("X-Model-Token", token)
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofByteArray(body))
              .build();
      var response =
          HttpClient.newBuilder()
              .connectTimeout(Duration.ofSeconds(4))
              .build()
              .send(req, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() == 400) {
        var error = mapper.readTree(response.body()).path("error").asText("模型输入校验失败");
        throw new BusinessException(
            ErrorCode.BAD_REQUEST, error.substring(0, Math.min(200, error.length())));
      }
      if (response.statusCode() != 200) throw new IllegalStateException();
      return mapper.readValue(response.body(), Map.class);
    } catch (BusinessException e) {
      throw e;
    } catch (Exception e) {
      throw new BusinessException(
          ErrorCode.BAD_REQUEST, "本机模型服务未就绪或输入不适用；本次未发布模型结果，请检查 /health 与服务日志");
    }
  }
}
