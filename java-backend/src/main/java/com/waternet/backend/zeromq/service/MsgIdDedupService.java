package com.waternet.backend.zeromq.service;

import com.waternet.backend.zeromq.config.ZeroMqProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 消息 ID 去重服务，防止发布端重发导致重复消费。
 *
 * <p>基于内存 Map + TTL 清理，单机演示场景足够；不持久化到数据库。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MsgIdDedupService {

    private final ZeroMqProperties properties;

    /** msgId → 首次接收时间戳（epoch millis） */
    private final ConcurrentHashMap<String, Long> cache = new ConcurrentHashMap<>();

    /**
     * 尝试登记 msgId。
     *
     * @return {@code true} 表示首次出现可继续处理；{@code false} 表示重复应丢弃
     */
    public boolean tryAccept(String msgId) {
        if (!StringUtils.hasText(msgId)) {
            return false;
        }
        evictExpired();
        Long previous = cache.putIfAbsent(msgId.trim(), System.currentTimeMillis());
        if (previous != null) {
            log.info("重复 msgId 已丢弃: {}", msgId);
            return false;
        }
        return true;
    }

    private void evictExpired() {
        long ttlMillis = properties.getDedup().getMsgIdCacheMinutes() * 60_000L;
        long now = System.currentTimeMillis();
        if (cache.size() < 100) {
            return;
        }
        Iterator<Map.Entry<String, Long>> it = cache.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> entry = it.next();
            if (now - entry.getValue() > ttlMillis) {
                it.remove();
            }
        }
    }

    /** 当前缓存大小（供状态接口展示） */
    public int cacheSize() {
        return cache.size();
    }
}
