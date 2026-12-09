package com.waternet.backend.order.dto.request;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 抢修工单指派请求。
 */
@Data
public class RepairOrderAssignRequest {

    @NotNull(message = "指派处理人不能为空")
    private Integer assignUserId;
}
