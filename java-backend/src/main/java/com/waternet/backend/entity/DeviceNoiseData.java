package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@TableName("device_noise_data")
public class DeviceNoiseData {

    private String deviceId;

    private LocalDateTime collectTime;

    private BigDecimal noiseFreq;

    private BigDecimal noiseDb;

    private byte[] rawBinary;
}
