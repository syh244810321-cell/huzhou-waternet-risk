package com.waternet.backend.risk.product;

import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class ProductHealthController {
  private volatile boolean applicationReady;

  @org.springframework.context.event.EventListener(
      org.springframework.boot.context.event.ApplicationReadyEvent.class)
  public void onReady() {
    applicationReady = true;
  }

  private final JdbcTemplate jdbc;
  private final ProductModelClient model;

  @GetMapping("/healthz")
  public ResponseEntity<Map<String, Object>> health() {
    boolean db = false, ai = false;
    try {
      db = Integer.valueOf(1).equals(jdbc.queryForObject("SELECT 1", Integer.class));
    } catch (Exception ignored) {
    }
    try {
      ai = model.call("/validation", Map.of()).containsKey("manifest");
    } catch (Exception ignored) {
    }
    return ResponseEntity.status(db && ai && applicationReady ? 200 : 503)
        .body(
            Map.of(
                "status",
                db && ai && applicationReady ? "ready" : "starting_or_degraded",
                "database",
                db ? "up" : "down",
                "frozenModel",
                ai ? "up" : "down",
                "version",
                "huzhou-product-20261201-v2.2"));
  }
}
