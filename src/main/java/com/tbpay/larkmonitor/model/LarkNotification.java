package com.tbpay.larkmonitor.model;

import lombok.Builder;
import lombok.Data;

/**
 * 从 Lark 通知弹窗中提取的信息
 */
@Data
@Builder
public class LarkNotification {

    /** 发送人名称 */
    private String senderName;

    /** 消息内容 */
    private String content;

    /** 来源（私信 / 群名称） */
    private String source;

    /** 唯一标识，用于去重（基于内容 hash） */
    private String dedupeKey;

    /** 抓取时间（毫秒时间戳） */
    private long capturedAt;
}
