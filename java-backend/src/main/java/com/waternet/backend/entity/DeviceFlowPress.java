package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("device_flow_press")
public class DeviceFlowPress {

    private String deviceId;

    private LocalDateTime collectTime;

    private BigDecimal flowValue;

    private BigDecimal pressValue;

    private Short dataSource;
}
