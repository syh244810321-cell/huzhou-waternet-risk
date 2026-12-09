package com.waternet.backend.zeromq.protocol;

/**
 * 跨语言 ZeroMQ JSON 消息协议常量（v1.0）。
 *
 * <p>Java / Python 两方须严格遵循本约定，通信全程使用 UTF-8 JSON 字符串，
 * <strong>不使用 Protobuf 等二进制协议</strong>。</p>
 *
 * <h2>传输格式</h2>
 * <pre>
 * ZMQ 帧1（主题）：AI_ALARM
 * ZMQ 帧2（消息体）：JSON 字符串
 * </pre>
 *
 * <h2>联调要求</h2>
 * <ul>
 *   <li>发布端（Python）bind {@code tcp://127.0.0.1:5556}</li>
 *   <li>订阅端（Java）connect 同一地址，先启动 Java 再启动发布端</li>
 *   <li>{@code version} 须为 {@link #VERSION}，{@code source} 须与主题匹配</li>
 * </ul>
 *
 * @see com.waternet.backend.zeromq.dto.message.AiAlarmMessage
 */
public final class ZmqMessageProtocol {

    /** 当前协议版本 */
    public static final String VERSION = "1.0";

    /** 日期时间格式：{@code yyyy-MM-dd HH:mm:ss} */
    public static final String DATETIME_PATTERN = "yyyy-MM-dd HH:mm:ss";

    // ── 主题 ─────────────────────────────────────────────────

    /** Python AI 漏损预警 */
    public static final String TOPIC_AI_ALARM = "AI_ALARM";

    // ── 来源标识 ─────────────────────────────────────────────

    public static final String SOURCE_PYTHON = "PYTHON";

    // ── 值域（与 PostgreSQL CHECK 约束对齐） ─────────────────

    /** 流量上限 m³/h，对齐 device_flow_press.flow_value */
    public static final double FLOW_MAX = 500.0;

    /** 压力下限 MPa */
    public static final double PRESS_MIN = 0.0;

    /** 压力上限 MPa，对齐 device_flow_press.press_value */
    public static final double PRESS_MAX = 1.6;

    /** 漏损等级下限 */
    public static final short LEAK_LEVEL_MIN = 1;

    /** 漏损等级上限 */
    public static final short LEAK_LEVEL_MAX = 3;

    /** AI 置信度上限 */
    public static final double CONFIDENCE_MAX = 1.0;

    private ZmqMessageProtocol() {
    }
}
