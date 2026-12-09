package com.waternet.backend.gis.geometry.dto;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** 新增管道结果：生成的多条两点管段、总长、自由端判定与锚点拓扑。 */
@Data
public class PipeCreateResult {

    private String anchorPipeNo;

    /** "start" | "end" */
    private String anchorEnd;

    private List<PipeCreateSegment> created;

    private List<String> pipeNos;

    private double totalLengthM;

    /** 最后一个新点 1 米内没有其他管段端点时为 true（延伸/补录场景） */
    private boolean freeEnd;

    /** 锚点管段的拓扑校验结果（沿用 detail 的 topology 结构） */
    private Map<String, Object> topology;

    private boolean bakedGeojsonStale;

    private String message;
}