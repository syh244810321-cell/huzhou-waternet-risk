package com.waternet.backend.zeromq.handler;

/**
 * ZeroMQ 主题消息处理器接口，按主题解耦业务逻辑。
 */
public interface ZmqMessageHandler {

    /** 本处理器负责的主题名称 */
    String topic();

    /**
     * 处理一条 JSON 消息体（不含 ZMQ 主题帧）。
     *
     * @param jsonBody 消息 JSON 字符串
     */
    void handle(String jsonBody);
}
