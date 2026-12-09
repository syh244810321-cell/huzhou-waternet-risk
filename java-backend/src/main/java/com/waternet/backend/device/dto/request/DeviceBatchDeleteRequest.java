package com.waternet.backend.device.dto.request;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 批量逻辑删除设备请求。
 */
@Data
public class DeviceBatchDeleteRequest {

    @NotEmpty(message = "设备ID列表不能为空")
    @Size(max = 100, message = "单次最多删除100台设备")
    private List<String> deviceIds;
}
