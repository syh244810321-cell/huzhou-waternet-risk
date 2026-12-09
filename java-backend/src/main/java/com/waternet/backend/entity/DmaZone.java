package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

@Data
@TableName("dma_zone")
public class DmaZone {

    @TableId(value = "zone_id", type = IdType.AUTO)
    private Integer zoneId;

    private String zoneName;

    private String zoneCode;

    private Integer adminUserId;

    private String zoneRemark;

    @TableLogic
    private Boolean isDelete;
}
