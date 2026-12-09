package com.waternet.backend.pipes;

import lombok.Data;

import java.util.List;

/**
 * 管道基本信息表 - 列定义（按 4 个分组）。
 */
@Data
public class PipePropertiesColumns {

    private List<ColumnGroup> groups;

    @Data
    public static class ColumnGroup {
        private String group;       // basic / hydraulic / operation / environment
        private String groupLabel;  // 基础属性 / 水力运行 / 运维管理 / 周边环境
        private List<ColumnDef> columns;
    }

    @Data
    public static class ColumnDef {
        private String key;
        private String label;
        private String type;        // string / number / integer / date
        private boolean filterable;
    }
}