package com.tbpay.larkmonitor.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 桥接服务配置
 */
@Data
@Component
@ConfigurationProperties(prefix = "bridge")
public class BridgeConfig {

    private Lark lark = new Lark();
    private Feishu feishu = new Feishu();
    private Bark bark = new Bark();
    private WxPusher wxPusher = new WxPusher();

    @Data
    public static class Lark {
        /** Lark 进程名 */
        private String processName = "Lark.exe";
        private int scanIntervalMs = 800;
        private int notificationMaxWidth = 700;
        private int notificationMaxHeight = 300;
        private int dedupeSize = 500;

        /**
         * 是否启用 Chromium DevTools Protocol 方案（推荐，无需截图）。
         * 启用后需要在 Lark 启动参数里加 --remote-debugging-port=9222
         */
        private boolean cdpEnabled = false;

        /** Chromium 远程调试端口，与 Lark 启动参数保持一致 */
        private int cdpPort = 9222;

        /**
         * 重要联系人列表（支持模糊匹配，只要消息来源包含其中任意一个关键字即触发）
         * 例如: ["张三", "老板", "Boss"]
         */
        private List<String> importantSenders = new ArrayList<>();

        /** 重要联系人消息的重复推送次数（默认 10 次） */
        private int urgentRepeatCount = 10;

        /** 重复推送间隔毫秒数（默认每 5 秒推一次） */
        private int urgentRepeatIntervalMs = 5000;
    }

    @Data
    public static class Feishu {
        /** 飞书自定义机器人 Webhook URL（可选，与 Bark 二选一或同时使用） */
        private String webhookUrl = "";

        /** 飞书机器人签名 Secret（可选） */
        private String secret = "";

        /** 通知标题前缀 */
        private String titlePrefix = "[Lark消息提醒]";
    }

    @Data
    public static class Bark {
        /**
         * 【必填】Bark 推送 Key
         * 打开 iPhone 上的 Bark App，首页显示的 key 字符串
         * 或完整的推送 URL 前缀，如 https://api.day.app/xxxxxx
         */
        private String key = "";

        /**
         * Bark 服务器地址（使用官方服务器无需修改）
         * 自建服务器时改为自己的地址
         */
        private String server = "https://api.day.app";

        /** 通知标题前缀 */
        private String titlePrefix = "[Lark消息提醒]";

        /**
         * 通知声音（留空使用默认）
         * 可选值见: https://bark.day.app/#/tutorial
         * 例如: alarm, anticipate, bell, birdsong, bloom 等
         */
        private String sound = "alarm";

        /**
         * 通知级别
         * active（默认）/ timeSensitive（时效性，可穿透专注模式）/ passive（安静）
         */
        private String level = "timeSensitive";

        /**
         * 通知分组（方便在 Bark App 中归类查看）
         */
        private String group = "Lark";

        /**
         * 是否自动复制消息内容到剪贴板
         */
        private boolean autoCopy = false;
    }

    @Data
    public static class WxPusher {
        /**
         * WxPusher AppToken（从 https://wxpusher.zjiecode.com/admin/ 创建应用后获取）
         * 留空则不推送微信
         */
        private String appToken = "";

        /**
         * 接收消息的用户 UID（在 WxPusher 管理台扫码关注后获取，多个用英文逗号分隔）
         * 例如: UID_xxxxxxxxxxxxxxxx
         */
        private String uids = "";

        /** 通知标题前缀 */
        private String titlePrefix = "[Lark消息提醒]";
    }
}
