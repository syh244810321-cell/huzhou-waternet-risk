package com.waternet.backend.pipes;

import com.waternet.backend.common.PageResult;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 管道基本信息表服务。
 *
 * 数据源：classpath:data/DemoPipes属性数据.xlsx（4 个 sheet 按 BH 合并为单行）。
 * 与 RiskBulkScoringService 走 risk_pipe 表（生产持久化）形成互补：
 *   - 本服务：DemoPipes 全量属性展示
 *   - BulkScoring：risk_pipe 评分 + 优先级
 *
 * 前端 PipePropertiesView 嵌入 /risk/overview 详情面板时按 pipeId 过滤。
 */
@Slf4j
@Service
public class PipePropertiesService {

    /** 各分组允许的字段（与 Excel 顺序保持一致）。 */
    private static final Map<String, List<String>> GROUPS = new LinkedHashMap<>();
    static {
        GROUPS.put("basic", List.of("PIPEAGE", "CZ", "GJ", "JOINTT", "INSTYPE", "GWLEV"));
        GROUPS.put("hydraulic", List.of("PRESS", "OPSST", "VELOC", "FLOW"));
        GROUPS.put("operation", List.of("ACCID", "INSPF", "REPCO2", "RENYR"));
        GROUPS.put("environment", List.of("GEO", "TRAF", "BLDENS", "RDTYPE"));
    }

    private static final List<String> FILTERABLE_KEYS = List.of(
            "CZ", "JOINTT", "INSTYPE", "OPSST",
            "ACCID", "INSPF", "RENYR",
            "GEO", "TRAF", "BLDENS", "RDTYPE"
    );

    private static final Map<String, String> ALIAS = new HashMap<>();
    static {
        ALIAS.put("管龄(年)\n(PIPEAGE)", "PIPEAGE");
        ALIAS.put("管龄", "PIPEAGE");
        ALIAS.put("管材\n(CZ)", "CZ");
        ALIAS.put("管材", "CZ");
        ALIAS.put("管径(mm)\n(GJ)", "GJ");
        ALIAS.put("管径", "GJ");
        ALIAS.put("接口类型\n(JOINTT)", "JOINTT");
        ALIAS.put("接口", "JOINTT");
        ALIAS.put("敷设类型\n(INSTYPE)", "INSTYPE");
        ALIAS.put("敷设", "INSTYPE");
        ALIAS.put("地下水位埋深(m)\n(GWLEV)", "GWLEV");
        ALIAS.put("地下水位埋深", "GWLEV");
        ALIAS.put("运行压力(MPa)\n(PRESS)", "PRESS");
        ALIAS.put("压力", "PRESS");
        ALIAS.put("运行状态\n(OPSST)", "OPSST");
        ALIAS.put("流速(m/s)\n(VELOC)", "VELOC");
        ALIAS.put("流速", "VELOC");
        ALIAS.put("管道流量(m³/h)\n(FLOW)", "FLOW");
        ALIAS.put("管道流量(l/s)\n(FLOW)", "FLOW");
        ALIAS.put("流量", "FLOW");
        ALIAS.put("历史事故次数\n(ACCID)", "ACCID");
        ALIAS.put("巡检频次(次/年)\n(INSPF)", "INSPF");
        ALIAS.put("大修/改造次数\n(REPCO2)", "REPCO2");
        ALIAS.put("最近改造年份\n(RENYR)", "RENYR");
        ALIAS.put("地质条件\n(GEO)", "GEO");
        ALIAS.put("交通负荷\n(TRAF)", "TRAF");
        ALIAS.put("建筑密度\n(BLDENS)", "BLDENS");
        ALIAS.put("道路类型\n(RDTYPE)", "RDTYPE");
    }

    private final List<PipePropertiesRow> rows = new ArrayList<>();
    private volatile PipePropertiesColumns columns;

    @PostConstruct
    public void init() {
        try {
            loadFromClasspath();
            log.info("[pipes-properties] 加载管段 {} 条", rows.size());
        } catch (Exception e) {
            log.warn("[pipes-properties] classpath Excel 加载失败：{}", e.getMessage());
        }
    }

    public PipePropertiesColumns getColumns() {
        ensureColumns();
        return columns;
    }

    public List<PipePropertiesRow> getAllRows() {
        return rows;
    }

    public PipePropertiesFilters getFilters() {
        Map<String, Map<String, Integer>> counter = new LinkedHashMap<>();
        for (String key : FILTERABLE_KEYS) counter.put(key, new LinkedHashMap<>());
        for (PipePropertiesRow r : rows) {
            for (String key : FILTERABLE_KEYS) {
                Object v = r.getFields().get(key);
                if (v == null) continue;
                String s = String.valueOf(v);
                if (s.isBlank()) continue;
                counter.get(key).merge(s, 1, Integer::sum);
            }
        }
        PipePropertiesFilters out = new PipePropertiesFilters();
        Map<String, List<PipePropertiesFilters.FilterValue>> map = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Integer>> e : counter.entrySet()) {
            List<PipePropertiesFilters.FilterValue> list = new ArrayList<>();
            e.getValue().entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(50)
                    .forEach(en -> list.add(new PipePropertiesFilters.FilterValue(en.getKey(), en.getValue())));
            map.put(e.getKey(), list);
        }
        out.setValues(map);
        return out;
    }

    public PageResult<PipePropertiesRow> page(String keyword, Map<String, List<String>> filters, Long page, Long size) {
        long p = page == null || page < 1 ? 1 : page;
        long s = size == null || size < 1 ? 20 : Math.min(size, 200);
        String needle = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);

        List<PipePropertiesRow> filtered = new ArrayList<>();
        for (PipePropertiesRow r : rows) {
            if (!matchFilters(r, filters)) continue;
            if (!needle.isEmpty() && !matchKeyword(r, needle)) continue;
            filtered.add(r);
        }

        long total = filtered.size();
        long from = (p - 1) * s;
        long to = Math.min(from + s, total);
        List<PipePropertiesRow> slice = from >= total ? List.of() : filtered.subList((int) from, (int) to);

        PageResult<PipePropertiesRow> out = new PageResult<>();
        out.setRecords(slice);
        out.setTotal(total);
        out.setPage(p);
        out.setSize(s);
        return out;
    }

    // ============== 加载 Excel ==============

    private void loadFromClasspath() throws Exception {
        ClassPathResource res = new ClassPathResource("data/DemoPipes属性数据.xlsx");
        if (!res.exists()) {
            log.warn("[pipes-properties] classpath:data/DemoPipes属性数据.xlsx 不存在");
            return;
        }
        try (InputStream is = res.getInputStream();
             Workbook wb = new XSSFWorkbook(is)) {
            Map<String, PipePropertiesRow> byBh = new LinkedHashMap<>();
            long[] nextId = {1};
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                Sheet sh = wb.getSheetAt(s);
                String sheetName = sh.getSheetName();
                List<String> allowed = GROUPS.get(groupOf(sheetName));
                if (allowed == null) continue;
                Row header = sh.getRow(0);
                if (header == null) continue;
                Map<Integer, String> colKey = new LinkedHashMap<>();
                for (int c = 0; c < header.getLastCellNum(); c++) {
                    String raw = readAny(header, c);
                    if (raw == null) continue;
                    String mapped = ALIAS.getOrDefault(raw.trim(), null);
                    if (mapped != null && allowed.contains(mapped)) {
                        colKey.put(c, mapped);
                    }
                }
                Integer bhCol = findBhColumn(header);
                for (int r = 1; r <= sh.getLastRowNum(); r++) {
                    Row row = sh.getRow(r);
                    if (row == null) continue;
                    String bh = bhCol == null ? null : readAny(row, bhCol);
                    if (bh == null || bh.isBlank()) continue;
                    final long id = nextId[0]++;
                    PipePropertiesRow target = byBh.computeIfAbsent(bh, k -> {
                        PipePropertiesRow nr = new PipePropertiesRow();
                        nr.setId(id);
                        nr.setBh(k);
                        Map<String, Object> f = new LinkedHashMap<>();
                        for (List<String> g : GROUPS.values()) for (String key : g) f.put(key, null);
                        nr.setFields(f);
                        return nr;
                    });
                    if (target.getSzdls() == null) {
                        String szdls = readAny(row, 2);
                        if (szdls != null && !szdls.isBlank()) target.setSzdls(szdls);
                    }
                    for (Map.Entry<Integer, String> e : colKey.entrySet()) {
                        Object v = readAny(row, e.getKey());
                        if (v != null) target.getFields().put(e.getValue(), v);
                    }
                }
            }
            rows.addAll(byBh.values());
            ensureColumns();
        }
    }

    private static String groupOf(String sheetName) {
        String n = sheetName.trim();
        if (n.contains("基础属性") || n.toLowerCase().contains("basic")) return "basic";
        if (n.contains("水力") || n.toLowerCase().contains("hydraulic")) return "hydraulic";
        if (n.contains("运维") || n.contains("管理") || n.toLowerCase().contains("operation")) return "operation";
        if (n.contains("周边") || n.contains("环境") || n.toLowerCase().contains("environment")) return "environment";
        return null;
    }

    private static Integer findBhColumn(Row header) {
        if (header == null) return null;
        Pattern p = Pattern.compile("(管段编号|编号|^bh$|pipe[_ ]?no)");
        for (int c = 0; c < header.getLastCellNum(); c++) {
            String raw = readAny(header, c);
            if (raw == null) continue;
            Matcher m = p.matcher(raw.toLowerCase(Locale.ROOT).trim());
            if (m.find()) return c;
        }
        return null;
    }

    private static String readAny(Row row, int col) {
        Cell cell = row.getCell(col);
        if (cell == null) return null;
        DataFormatter fmt = new DataFormatter();
        try {
            String s = fmt.formatCellValue(cell).trim();
            return s.isEmpty() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private void ensureColumns() {
        if (columns != null) return;
        List<PipePropertiesColumns.ColumnGroup> groups = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : GROUPS.entrySet()) {
            List<PipePropertiesColumns.ColumnDef> defs = new ArrayList<>();
            for (String key : e.getValue()) {
                PipePropertiesColumns.ColumnDef d = new PipePropertiesColumns.ColumnDef();
                d.setKey(key);
                d.setLabel(labelOf(key));
                d.setType(typeOf(key));
                d.setFilterable(FILTERABLE_KEYS.contains(key));
                defs.add(d);
            }
            PipePropertiesColumns.ColumnGroup g = new PipePropertiesColumns.ColumnGroup();
            g.setGroup(e.getKey());
            g.setGroupLabel(labelOf(e.getKey()));
            g.setColumns(defs);
            groups.add(g);
        }
        columns = new PipePropertiesColumns();
        columns.setGroups(groups);
    }

    private static String labelOf(String key) {
        return switch (key) {
            case "basic" -> "基础属性";
            case "hydraulic" -> "水力运行";
            case "operation" -> "运维管理";
            case "environment" -> "周边环境";
            case "PIPEAGE" -> "管龄(年)";
            case "CZ" -> "管材";
            case "GJ" -> "管径(mm)";
            case "JOINTT" -> "接口类型";
            case "INSTYPE" -> "敷设类型";
            case "GWLEV" -> "地下水位埋深(m)";
            case "PRESS" -> "运行压力(MPa)";
            case "OPSST" -> "运行状态";
            case "VELOC" -> "流速(m/s)";
            case "FLOW" -> "管道流量(m³/h)";
            case "ACCID" -> "历史事故次数";
            case "INSPF" -> "巡检频次(次/年)";
            case "REPCO2" -> "大修/改造次数";
            case "RENYR" -> "最近改造年份";
            case "GEO" -> "地质条件";
            case "TRAF" -> "交通负荷";
            case "BLDENS" -> "建筑密度";
            case "RDTYPE" -> "道路类型";
            default -> key;
        };
    }

    private static String typeOf(String key) {
        return switch (key) {
            case "PIPEAGE", "GJ", "GWLEV", "PRESS", "VELOC", "FLOW",
                 "INSPF", "REPCO2", "RENYR" -> "number";
            case "ACCID" -> "integer";
            default -> "string";
        };
    }

    private boolean matchFilters(PipePropertiesRow r, Map<String, List<String>> filters) {
        if (filters == null || filters.isEmpty()) return true;
        for (Map.Entry<String, List<String>> e : filters.entrySet()) {
            List<String> allow = e.getValue();
            if (allow == null || allow.isEmpty()) continue;
            String s = String.valueOf(r.getFields().getOrDefault(e.getKey(), ""));
            if (!allow.contains(s)) return false;
        }
        return true;
    }

    private boolean matchKeyword(PipePropertiesRow r, String needle) {
        if (r.getBh() != null && r.getBh().toLowerCase(Locale.ROOT).contains(needle)) return true;
        if (r.getSzdls() != null && r.getSzdls().toLowerCase(Locale.ROOT).contains(needle)) return true;
        for (Object v : r.getFields().values()) {
            if (v == null) continue;
            if (String.valueOf(v).toLowerCase(Locale.ROOT).contains(needle)) return true;
        }
        return false;
    }
}