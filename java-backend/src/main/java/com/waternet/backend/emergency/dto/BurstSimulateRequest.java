package com.waternet.backend.emergency.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 爆管关阀 / 停水范围推演请求。
 */
@Data
public class BurstSimulateRequest {

    /** 限定推演分区；为空则全管网 */
    private Integer zoneId;

    @NotEmpty(message = "至少指定一条爆管管段")
    @Valid
    private List<BurstPipeDto> burstPipes = new ArrayList<>();

    /** 手工指定需关闭的阀门 ID */
    private List<Integer> manualValveIds = new ArrayList<>();

    /** 场景备注（前端展示用） */
    private String scenarioNote;
}
