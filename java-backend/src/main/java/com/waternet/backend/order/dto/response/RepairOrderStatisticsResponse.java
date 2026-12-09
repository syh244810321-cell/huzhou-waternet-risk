package com.waternet.backend.order.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 工单数量统计（按状态分组），供联调与看板概览使用。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RepairOrderStatisticsResponse {

    private long total;

    private long pending;

    private long inProgress;

    private long completed;
}
