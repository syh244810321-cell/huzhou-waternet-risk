package com.waternet.backend.risk.attributes;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Year;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L1 管段属性可修订字段白名单（改进设计 D6 / 路线图 P1-5）。
 *
 * <p>只有这里列出的字段允许修订；每个字段对应评分输入的一个 {@code source_attributes} 键，
 * 需要同步的镜像列写在 {@code column}。管龄不开放修订——它由建成年份动态计算。</p>
 *
 * <p>白名单之外的字段一律拒绝，避免把任意 JSON 写进管段档案。</p>
 */
public final class PipeAttributeSchema {

    public static final String GROUP_BASIC = "基础属性";
    public static final String GROUP_HYDRAULIC = "水力条件";
    public static final String GROUP_OPERATIONS = "运行维护";
    public static final String GROUP_ENVIRONMENT = "环境条件";

    private static final String TYPE_TEXT = "text";
    private static final String TYPE_INTEGER = "integer";
    private static final String TYPE_DECIMAL = "decimal";

    private static final int TEXT_MAX_LENGTH = 50;
    private static final int CURRENT_YEAR = Year.now().getValue();

    /**
     * @param field    后端字段名（接口使用）
     * @param sourceKey source_attributes 中的键（评分实际读取的键）
     * @param label    展示名
     * @param group    分组
     * @param type     text / integer / decimal
     * @param unit     单位（可空）
     * @param column   risk_pipe 需同步的镜像列（可空）
     * @param min      数值下限（可空）
     * @param max      数值上限（可空）
     */
    public record FieldDef(String field, String sourceKey, String label, String group, String type,
                           String unit, String column, Double min, Double max) {
        public boolean numeric() {
            return !TYPE_TEXT.equals(type);
        }
    }

    private static final List<FieldDef> FIELDS = List.of(
            new FieldDef("installYear", "JSNF", "建成年份", GROUP_BASIC, TYPE_INTEGER, "年", "install_year", 1900d, (double) CURRENT_YEAR),
            new FieldDef("material", "CZ", "管材", GROUP_BASIC, TYPE_TEXT, null, "material", null, null),
            new FieldDef("diameterMm", "GJ", "管径", GROUP_BASIC, TYPE_INTEGER, "mm", "diameter_mm", 1d, 5000d),
            new FieldDef("startDepthM", "QDMS", "起点埋深", GROUP_BASIC, TYPE_DECIMAL, "m", null, 0d, 100d),
            new FieldDef("endDepthM", "ZDMS", "终点埋深", GROUP_BASIC, TYPE_DECIMAL, "m", null, 0d, 100d),
            new FieldDef("isBranch", "ISSUB", "是否支管（0否1是）", GROUP_BASIC, TYPE_INTEGER, null, null, 0d, 1d),
            new FieldDef("jointType", "JOINTT", "接口形式", GROUP_BASIC, TYPE_TEXT, null, "joint_type", null, null),
            new FieldDef("installType", "INSTYPE", "敷设方式", GROUP_BASIC, TYPE_TEXT, null, "install_type", null, null),
            new FieldDef("groundwaterLevelM", "GWLEV", "地下水位", GROUP_BASIC, TYPE_DECIMAL, "m", null, -100d, 100d),

            new FieldDef("pressureMpa", "PRESS", "运行压力", GROUP_HYDRAULIC, TYPE_DECIMAL, "MPa", "pressure_mpa", 0d, 10d),
            new FieldDef("operationStatus", "OPSST", "运行状态", GROUP_HYDRAULIC, TYPE_TEXT, null, null, null, null),
            new FieldDef("velocityMs", "VELOC", "流速", GROUP_HYDRAULIC, TYPE_DECIMAL, "m/s", "velocity_ms", 0d, 20d),
            new FieldDef("flowLps", "FLOW", "流量", GROUP_HYDRAULIC, TYPE_DECIMAL, "L/s", "flow_lps", 0d, 1_000_000d),

            new FieldDef("accidentCount", "ACCID", "历史事故次数", GROUP_OPERATIONS, TYPE_INTEGER, "次", "historical_accidents", 0d, 99d),
            new FieldDef("inspectionPerYear", "INSPF", "年巡检次数", GROUP_OPERATIONS, TYPE_INTEGER, "次", null, 0d, 999d),
            new FieldDef("majorRepairs", "REPCO2", "大修次数", GROUP_OPERATIONS, TYPE_INTEGER, "次", null, 0d, 99d),
            new FieldDef("lastRenovationYear", "RENYR", "最近改造年份", GROUP_OPERATIONS, TYPE_INTEGER, "年", null, 0d, (double) CURRENT_YEAR),

            new FieldDef("geo", "GEO", "地质条件", GROUP_ENVIRONMENT, TYPE_TEXT, null, "geo_condition", null, null),
            new FieldDef("traffic", "TRAF", "交通荷载", GROUP_ENVIRONMENT, TYPE_TEXT, null, "traffic", null, null),
            new FieldDef("buildingDensity", "BLDENS", "建筑密度", GROUP_ENVIRONMENT, TYPE_TEXT, null, "building_density", null, null),
            new FieldDef("roadType", "RDTYPE", "道路类型", GROUP_ENVIRONMENT, TYPE_TEXT, null, "road_type", null, null)
    );

    private static final Map<String, FieldDef> BY_FIELD = buildIndex();

    private PipeAttributeSchema() {
    }

    public static List<FieldDef> fields() {
        return FIELDS;
    }

    public static FieldDef find(String field) {
        return field == null ? null : BY_FIELD.get(field);
    }

    /**
     * 读取当前有效值：建成年份取列值（评分口径以列覆盖 JSON），其余取 source_attributes。
     * 容错解析，脏数据只会返回 null，不阻断页面。
     */
    public static Object currentValue(FieldDef def, Map<String, Object> json, Object installYear) {
        if ("installYear".equals(def.field())) {
            return lenientInteger(installYear);
        }
        Object raw = json == null ? null : json.get(def.sourceKey());
        if (raw == null) {
            return null;
        }
        if (TYPE_INTEGER.equals(def.type())) {
            return lenientInteger(raw);
        }
        if (TYPE_DECIMAL.equals(def.type())) {
            return lenientDecimal(raw);
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 严格解析提交值：空串/空白视为清空（建成年份除外）；数值越界、非整数、文本超长一律拒绝。
     */
    public static Object normalize(FieldDef def, Object raw) {
        boolean blank = raw == null || String.valueOf(raw).trim().isEmpty();
        if (TYPE_TEXT.equals(def.type())) {
            if (blank) {
                return null;
            }
            String text = String.valueOf(raw).trim();
            if (text.length() > TEXT_MAX_LENGTH) {
                throw invalid(def, "不能超过 " + TEXT_MAX_LENGTH + " 个字符");
            }
            return text;
        }
        if (blank) {
            if ("installYear".equals(def.field())) {
                throw invalid(def, "不能为空");
            }
            return null;
        }
        BigDecimal number;
        try {
            number = new BigDecimal(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            throw invalid(def, "须为数字");
        }
        if (TYPE_INTEGER.equals(def.type())) {
            if (number.stripTrailingZeros().scale() > 0) {
                throw invalid(def, "须为整数");
            }
            checkRange(def, number);
            return number.intValueExact();
        }
        BigDecimal rounded = number.setScale(4, RoundingMode.HALF_UP);
        checkRange(def, rounded);
        return rounded.doubleValue();
    }

    /** 比较两个已归一化的值是否相同；数值按大小比较，文本按字符串比较。 */
    public static boolean sameValue(Object left, Object right) {
        if (left == null && right == null) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left instanceof Number a && right instanceof Number b) {
            return Double.compare(a.doubleValue(), b.doubleValue()) == 0;
        }
        return String.valueOf(left).equals(String.valueOf(right));
    }

    /** 审计展示用：去掉数值无意义的小数位，null 返回 null。 */
    public static String display(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Double d) {
            return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }

    private static void checkRange(FieldDef def, BigDecimal value) {
        if (def.min() != null && value.compareTo(BigDecimal.valueOf(def.min())) < 0) {
            throw invalid(def, "不能小于 " + display(def.min()));
        }
        if (def.max() != null && value.compareTo(BigDecimal.valueOf(def.max())) > 0) {
            throw invalid(def, "不能大于 " + display(def.max()));
        }
    }

    private static BusinessException invalid(FieldDef def, String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, "属性「" + def.label() + "」" + message);
    }

    private static Integer lenientInteger(Object raw) {
        if (raw instanceof Number n) {
            return (int) Math.round(n.doubleValue());
        }
        try {
            return new BigDecimal(String.valueOf(raw).trim()).setScale(0, RoundingMode.HALF_UP).intValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double lenientDecimal(Object raw) {
        if (raw instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return new BigDecimal(String.valueOf(raw).trim()).doubleValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Map<String, FieldDef> buildIndex() {
        Map<String, FieldDef> map = new LinkedHashMap<>();
        for (FieldDef def : FIELDS) {
            map.put(def.field(), def);
        }
        return Map.copyOf(map);
    }
}