package com.waternet.backend.iot.poller;

import com.ghgande.j2mod.modbus.facade.ModbusTCPMaster;
import com.ghgande.j2mod.modbus.procimg.Register;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.iot.config.IotProperties;
import com.waternet.backend.iot.dto.internal.NormalizedIotReading;
import com.waternet.backend.iot.service.IotDataIngestService;
import com.waternet.backend.iot.service.IotDataValidationService;
import com.waternet.backend.iot.service.IotDeviceRegistryService;
import com.waternet.backend.iot.service.IotStatusService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Modbus TCP 有线设备轮询器：按配置周期读取保持寄存器，解析流量/压力并入库。
 */
@Slf4j
@Component
public class ModbusTcpPoller {

    private final IotProperties properties;
    private final IotDeviceRegistryService deviceRegistry;
    private final IotDataValidationService validationService;
    private final IotDataIngestService ingestService;
    private final IotStatusService statusService;

    private final AtomicBoolean shutdown = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;
    private ModbusTCPMaster master;

    public ModbusTcpPoller(IotProperties properties,
                           IotDeviceRegistryService deviceRegistry,
                           IotDataValidationService validationService,
                           IotDataIngestService ingestService,
                           IotStatusService statusService) {
        this.properties = properties;
        this.deviceRegistry = deviceRegistry;
        this.validationService = validationService;
        this.ingestService = ingestService;
        this.statusService = statusService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!properties.isEnabled() || !properties.getModbus().isEnabled()) {
            log.info("Modbus TCP 轮询器已禁用");
            return;
        }
        if (properties.getModbus().getDevices().isEmpty()) {
            log.warn("Modbus 设备映射为空，轮询器不启动");
            return;
        }

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "modbus-poller");
            t.setDaemon(true);
            return t;
        });

        long interval = properties.getModbus().getPollIntervalMs();
        scheduler.scheduleWithFixedDelay(this::pollAll, 2_000, interval, TimeUnit.MILLISECONDS);
        log.info("Modbus TCP 轮询器已启动: {}:{}, interval={}ms",
                properties.getModbus().getHost(), properties.getModbus().getPort(), interval);
    }

    @PreDestroy
    public void shutdown() {
        shutdown.set(true);
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        disconnectQuietly();
        log.info("Modbus TCP 轮询器已关闭");
    }

    private void pollAll() {
        if (shutdown.get()) {
            return;
        }

        statusService.recordModbusPoll();
        IotProperties.Modbus modbus = properties.getModbus();

        try {
            ensureConnected(modbus);
            boolean anySuccess = false;

            for (IotProperties.ModbusDeviceMapping mapping : modbus.getDevices()) {
                if (pollDevice(mapping)) {
                    anySuccess = true;
                }
            }

            if (anySuccess) {
                statusService.markModbusSuccess();
            }
        } catch (Exception ex) {
            statusService.markModbusError(ex.getMessage());
            log.warn("Modbus 轮询异常: {}", ex.getMessage());
            disconnectQuietly();
        }
    }

    private boolean pollDevice(IotProperties.ModbusDeviceMapping mapping) {
        PipeDevice device = deviceRegistry.findByDeviceId(mapping.getDeviceId());
        if (device == null) {
            log.warn("Modbus 映射设备不存在: deviceId={}", mapping.getDeviceId());
            return false;
        }

        try {
            Register[] registers = master.readMultipleRegisters(
                    mapping.getUnitId(),
                    mapping.getRegisterStart(),
                    mapping.getRegisterCount());

            if (registers == null || registers.length < 2) {
                log.warn("Modbus 寄存器读数不足: deviceId={}, unitId={}",
                        mapping.getDeviceId(), mapping.getUnitId());
                return false;
            }

            // Modbus 保持寄存器为 uint16；j2mod 可能以有符号 int 返回，须掩码还原
            int flowRaw = registers[0].getValue() & 0xFFFF;
            int pressRaw = registers[1].getValue() & 0xFFFF;

            NormalizedIotReading reading = validationService.normalizeModbus(device, flowRaw, pressRaw);
            return ingestService.ingest(reading);
        } catch (Exception ex) {
            log.warn("Modbus 设备读取失败: deviceId={}, unitId={}, error={}",
                    mapping.getDeviceId(), mapping.getUnitId(), ex.getMessage());
            return false;
        }
    }

    private void ensureConnected(IotProperties.Modbus modbus) throws Exception {
        if (master != null && master.isConnected()) {
            return;
        }
        disconnectQuietly();
        master = new ModbusTCPMaster(modbus.getHost(), modbus.getPort(), modbus.getConnectTimeoutMs(), false);
        master.connect();
        log.info("Modbus TCP 已连接: {}:{}", modbus.getHost(), modbus.getPort());
    }

    private void disconnectQuietly() {
        if (master == null) {
            return;
        }
        try {
            master.disconnect();
        } catch (Exception ignored) {
            // 关闭阶段忽略
        }
        master = null;
    }
}
