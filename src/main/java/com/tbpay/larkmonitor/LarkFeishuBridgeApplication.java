package com.tbpay.larkmonitor;

import com.tbpay.larkmonitor.config.BridgeConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
/**
 * Lark → Bark 消息桥接服务
 *
 * <p><b>原理：</b>通过 Windows SetWinEventHook 实时监听 Lark.exe 的窗口事件，
 * 捕获通知弹窗文本 / 主窗口未读数变化后，推送到 iPhone Bark。</p>
 */
@SpringBootApplication
@EnableConfigurationProperties
public class LarkFeishuBridgeApplication {

    private static final Logger log = LoggerFactory.getLogger(LarkFeishuBridgeApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(LarkFeishuBridgeApplication.class, args);
    }

    @Bean
    public CommandLineRunner onStartup(BridgeConfig config) {
        return args -> {
            log.info("══════════════════════════════════════════════════════");
            log.info("  Lark → 飞书 桥接服务已启动");
            log.info("  监控目标进程: {}", config.getLark().getProcessName());
            log.info("  Bark Key: {}", config.getBark().getKey().isBlank()
                    ? "⚠️ 未配置！" : "✅ 已配置");
            log.info("══════════════════════════════════════════════════════");
            log.info("请确保：");
            log.info("  1. Lark 客户端已启动并登录");
            log.info("  2. Lark 通知权限已开启（Lark 设置 → 通知 → 开启桌面通知）");
            log.info("  3. Bark Key 已在 application.yml 中填写");
        };
    }
}
