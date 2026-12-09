package com.waternet.backend.device.dto.request;

import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 单独修改设备在线/离线状态请求。
 */
@Data
public class DeviceStatusUpdateRequest {

    /** true=在线 false=离线 */
    @NotNull(message = "设备状态不能为空")
    private Boolean deviceStatus;
}
