package com.waternet.backend.risk.events.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 手工标注风险事件的请求体（P2-1）。
 */
@Data
public class PipeEventCreateRequest {

    private String pipeNo;

    /** burst/leak/pressure/degradation/manual，缺省 manual */
    private String eventType;

    /** 1 提示 2 关注 3 严重，缺省 2 */
    private Integer severity;

    private String title;

    private String description;

    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime occurredAt;
}