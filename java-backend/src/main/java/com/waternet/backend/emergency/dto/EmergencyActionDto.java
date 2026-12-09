package com.waternet.backend.emergency.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 应急调度行动建议。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EmergencyActionDto {

    /** VALVE_CLOSE / OUTAGE_NOTIFY / REPAIR_PRIORITY */
    private String actionType;

    private String title;

    private String detail;

    /** 1=紧急 2=重要 3=一般 */
    private Integer priority;
}
