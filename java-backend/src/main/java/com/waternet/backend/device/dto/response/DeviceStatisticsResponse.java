package com.waternet.backend.device.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 设备数量统计，供系统首页数据看板使用。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DeviceStatisticsResponse {

    /** 设备总数（含已停用） */
    private long total;

    /**
     * 已启用设备数（{@code pipe_device.device_status = true}）。
     *
     * <p>注意这是**配置开关**，不是"正在上报"。采集停了它照样是 true。</p>
     */
    private long online;

    /** 已停用设备数 = total − online */
    private long offline;

    /**
     * **上报中**设备数：最近有新鲜读数的设备（读数未过期，见
     * {@code RealtimeDashboardService.markStale}）。
     *
     * <p>为什么不复用 {@link #online}：那个是配置开关，采集断了也还是 true ——
     * 只看它的话，数据全停了大屏仍报"100% 在线"，属于界面骗人。
     * 大屏的"在线率"应该看这个。</p>
     */
    private long reporting;
}
