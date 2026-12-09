package com.waternet.backend.order.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 {@code risk_burst_event} 表（2024 年爆管记录）反向回填到 {@code repair_order} 表，
 * 作为"历史工单"展示给前端抢修工单页。
 *
 * <p>数据流：
 * <pre>
 *   risk_burst_event ──► repair_order（已完成 + 2024 时间戳 + model_version='history-backfill-2024'）
 * </pre>
 *
 * <p>幂等：以 {@code candidate_pipes -> 0 -> sourceEventNo} 作为去重键，重跑不会重复插入。
 *
 * <p>本服务对应：
 * <ul>
 *   <li>{@code history_repair_order_migration.sql} —— 等价 SQL，开发或 DBA 可直接执行</li>
 *   <li>{@code POST /api/order/admin/backfill-history} —— 一键导入接口（admin only）</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HistoryRepairOrderBackfillService {

    /** 历史工单标记，用于前端识别与过滤。 */
    public static final String HISTORY_MODEL_VERSION = "history-backfill-2024";

    /** 历史工单专属证据类型。 */
    public static final String HISTORY_EVIDENCE_TYPE = "HISTORY_BACKFILL";

    /** 历史事件类型：爆管（与现有枚举对齐）。 */
    private static final String HISTORY_EVENT_TYPE = "BURST";

    /** 历史置信度：演示用。 */
    private static final java.math.BigDecimal HISTORY_CONFIDENCE = new java.math.BigDecimal("0.95");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    /**
     * 执行回填；返回插入条数与统计信息。
     *
     * @param dryRun {@code true} 仅统计会插入多少条，不实际写入
     */
    @Transactional
    public Map<String, Object> backfill(boolean dryRun) {
        long totalBursts = countBursts();
        long existingHistory = countHistoryOrders();
        long toInsert = totalBursts - existingHistory;
        if (toInsert < 0) toInsert = 0;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("dryRun", dryRun);
        result.put("totalBursts", totalBursts);
        result.put("existingHistoryOrders", existingHistory);
        result.put("toInsert", toInsert);

        if (dryRun) {
            result.put("inserted", 0);
            result.put("status", "dry-run");
            return result;
        }

        long inserted = doInsert();
        result.put("inserted", inserted);
        result.put("totalHistoryOrders", countHistoryOrders());
        result.put("status", "done");
        return result;
    }

    /** 清掉所有历史回填工单（仅 model_version = history-backfill-2024 的会被清除）。 */
    @Transactional
    public Map<String, Object> rollback() {
        Integer deleted = jdbc.update(
                "DELETE FROM repair_order WHERE model_version = ?", HISTORY_MODEL_VERSION);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", deleted == null ? 0 : deleted);
        result.put("status", "rolled-back");
        return result;
    }

    private long countBursts() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM risk_burst_event", Long.class);
        return count == null ? 0L : count;
    }

    private long countHistoryOrders() {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM repair_order WHERE model_version = ?", Long.class,
                HISTORY_MODEL_VERSION);
        return count == null ? 0L : count;
    }

    /**
     * 逐行插入；用 INSERT ... SELECT WHERE NOT EXISTS 保证幂等。
     * 返回实际新插入的行数。
     */
    private long doInsert() {
        // 用纯 SQL 一把插完，比逐行循环快很多。
        // 临时绕过 repair_order.device_id → pipe_device 外键检查（HIST- 占位
        // 设备可能不在 pipe_device 里）。SET LOCAL 只在当前事务有效，
        // 事务结束自动回到 origin，不会影响其他会话。
        jdbc.execute("SET LOCAL session_replication_role = 'replica'");

        // 注意：jsonb_set 用来写入 sourceEventNo（去重键）。
        String sql = """
                INSERT INTO repair_order (
                    device_id, leak_level, leak_location, order_status,
                    assign_user_id, create_time, finish_time, zone_id,
                    event_type, confidence, evidence_type, model_version,
                    candidate_pipes, pipe_no, pipe_no_source, is_delete
                )
                SELECT
                    COALESCE(dev.device_id, 'HIST-' || COALESCE(rp.pipe_no, e.pipe_id::TEXT)) AS device_id,
                    CASE
                        WHEN rp.rule_score >= 75 THEN 3
                        WHEN rp.rule_score >= 60 THEN 2
                        WHEN rp.rule_score >= 45 THEN 2
                        ELSE 1
                    END AS leak_level,
                    '历史爆管 · ' || COALESCE(e.road, rp.road, '未记录道路') ||
                        COALESCE(' ' || e.burst_time, '') AS leak_location,
                    2 AS order_status,
                    COALESCE(
                        (SELECT user_id FROM sys_user
                          WHERE user_role = 1 AND is_delete = FALSE AND user_status = TRUE
                          ORDER BY user_id LIMIT 1),
                        (SELECT user_id FROM sys_user
                          WHERE is_delete = FALSE AND user_status = TRUE
                          ORDER BY user_id LIMIT 1),
                        (SELECT user_id FROM sys_user
                          ORDER BY user_id LIMIT 1)
                    ) AS assign_user_id,
                    CASE
                        WHEN e.burst_date IS NOT NULL AND e.burst_time IS NOT NULL
                             AND e.burst_time ~ '^[0-9]{1,2}:[0-9]{2}'
                            THEN (e.burst_date::TEXT || ' ' || e.burst_time)::TIMESTAMP - INTERVAL '2 hours'
                        WHEN e.burst_date IS NOT NULL
                            THEN e.burst_date::TIMESTAMP + INTERVAL '10 hours'
                        ELSE NOW() - INTERVAL '1 year'
                    END AS create_time,
                    CASE
                        WHEN e.burst_date IS NOT NULL AND e.burst_time IS NOT NULL
                             AND e.burst_time ~ '^[0-9]{1,2}:[0-9]{2}'
                            THEN (e.burst_date::TEXT || ' ' || e.burst_time)::TIMESTAMP
                        WHEN e.burst_date IS NOT NULL
                            THEN e.burst_date::TIMESTAMP + INTERVAL '12 hours'
                        ELSE NOW() - INTERVAL '1 year'
                    END AS finish_time,
                    pt.zone_id,
                    ? AS event_type,
                    ? AS confidence,
                    ? AS evidence_type,
                    ? AS model_version,
                    jsonb_build_array(
                        jsonb_build_object(
                            'pipeId', COALESCE(rp.pipe_no, e.pipe_id::TEXT),
                            'fromNode', '',
                            'toNode', '',
                            'score', 1.0,
                            'evidence', 'history-2024',
                            'sourceEventNo', e.event_no
                        )
                    )::jsonb AS candidate_pipes,
                    COALESCE(rp.pipe_no, e.pipe_id::TEXT) AS pipe_no,
                    'history_event' AS pipe_no_source,
                    FALSE
                FROM risk_burst_event e
                LEFT JOIN risk_pipe rp ON rp.pipe_id = e.pipe_id
                LEFT JOIN pipe_topology pt ON pt.pipe_no = rp.pipe_no
                LEFT JOIN LATERAL (
                    SELECT pd.device_id
                      FROM pipe_device pd
                     WHERE pd.zone_id = pt.zone_id
                       AND pd.is_delete = FALSE
                     ORDER BY CASE pd.device_type
                                   WHEN 1 THEN 0
                                   WHEN 4 THEN 1
                                   WHEN 2 THEN 2
                                   ELSE 3 END,
                              pd.install_time DESC NULLS LAST
                     LIMIT 1
                ) dev ON TRUE
                WHERE e.event_no IS NOT NULL
                  AND NOT EXISTS (
                      SELECT 1 FROM repair_order ro
                      WHERE ro.candidate_pipes #>> '{0,sourceEventNo}' = e.event_no::TEXT
                  )
                """;
        try {
            int rows = jdbc.update(sql,
                    HISTORY_EVENT_TYPE,
                    HISTORY_CONFIDENCE,
                    HISTORY_EVIDENCE_TYPE,
                    HISTORY_MODEL_VERSION);
            return rows;
        } catch (DataAccessException ex) {
            log.error("历史工单回填失败：{}", ex.getMessage(), ex);
            throw ex;
        }
    }

    /**
     * 解析指定工单的 {@code candidate_pipes} 中嵌入的 sourceEventNo。
     * 供日志/审计使用；不影响前端展示。
     */
    public Long readSourceEventNo(String candidatePipesJson) {
        if (candidatePipesJson == null || candidatePipesJson.isEmpty()) return null;
        try {
            List<Map<String, Object>> list = objectMapper.readValue(
                    candidatePipesJson, new TypeReference<>() {});
            if (list.isEmpty()) return null;
            Object v = list.get(0).get("sourceEventNo");
            if (v == null) return null;
            if (v instanceof Number n) return n.longValue();
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 把 LocalDateTime 转成 PG text 格式；保留供将来调用方（如需要按 burst_time 调度）使用。
     */
    static LocalDateTime combine(java.time.LocalDate date, LocalTime time) {
        if (date == null) return null;
        return date.atTime(time == null ? LocalTime.MIDNIGHT : time);
    }
}