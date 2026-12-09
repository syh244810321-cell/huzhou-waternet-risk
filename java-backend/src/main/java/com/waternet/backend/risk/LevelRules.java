package com.waternet.backend.risk;

/**
 * 风险等级与配色的唯一实现（改进设计 D3）。
 *
 * <p>四档口径：≥75 高、≥60 较高、≥45 中、&lt;45 低。后端只在这里定阈值，
 * 前端一律使用接口返回的 {@code level} 与 {@code levelColor}，禁止再写阈值。</p>
 */
public final class LevelRules {

    public static final double HIGH_THRESHOLD = 75.0;
    public static final double MEDIUM_HIGH_THRESHOLD = 60.0;
    public static final double MEDIUM_THRESHOLD = 45.0;

    public static final String HIGH = "高风险";
    public static final String MEDIUM_HIGH = "较高风险";
    public static final String MEDIUM = "中风险";
    public static final String LOW = "低风险";

    private LevelRules() {
    }

    public static String levelOf(double score) {
        if (score >= HIGH_THRESHOLD) {
            return HIGH;
        }
        if (score >= MEDIUM_HIGH_THRESHOLD) {
            return MEDIUM_HIGH;
        }
        if (score >= MEDIUM_THRESHOLD) {
            return MEDIUM;
        }
        return LOW;
    }

    /** 与前端约定的四档色值，避免 2D/3D/列表各写一套。 */
    public static String colorOf(String level) {
        if (level == null) {
            return "#52c41a";
        }
        return switch (level) {
            case HIGH -> "#f5222d";
            case MEDIUM_HIGH -> "#fa8c16";
            case MEDIUM -> "#fadb14";
            default -> "#52c41a";
        };
    }

    /** 由等级推导处置优先级，优先级不再单独维护另一套阈值。 */
    public static String priorityOf(String level) {
        if (HIGH.equals(level)) {
            return "P0";
        }
        if (MEDIUM_HIGH.equals(level)) {
            return "P1";
        }
        return "P2";
    }
}