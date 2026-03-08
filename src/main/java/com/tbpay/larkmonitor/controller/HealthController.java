package com.tbpay.larkmonitor.controller;

import com.tbpay.larkmonitor.config.BridgeConfig;
import com.tbpay.larkmonitor.model.LarkNotification;
import com.tbpay.larkmonitor.service.FeishuNotifyService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 健康检查 + 测试接口
 */
@RestController
public class HealthController {

    private final BridgeConfig config;
    private final FeishuNotifyService notifyService;

    public HealthController(BridgeConfig config, FeishuNotifyService notifyService) {
        this.config = config;
        this.notifyService = notifyService;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("status", "UP");
        info.put("service", "lark-feishu-bridge");
        info.put("monitorTarget", config.getLark().getProcessName());
        info.put("scanIntervalMs", config.getLark().getScanIntervalMs());
        info.put("barkConfigured", !config.getBark().getKey().isBlank());
        return ResponseEntity.ok(info);
    }

    /**
     * 手动触发一条测试 Bark 推送，验证配置是否正确
     * 访问：http://localhost:8090/test/bark
     */
    @GetMapping("/test/bark")
    public ResponseEntity<String> testBark() {
        notifyService.sendLarkNotification(
                LarkNotification.builder()
                        .senderName("测试发送人")
                        .content("这是一条测试消息，如果你收到说明 Bark 配置正确！")
                        .source("私信")
                        .dedupeKey("test-" + System.currentTimeMillis())
                        .capturedAt(System.currentTimeMillis())
                        .build()
        );
        return ResponseEntity.ok("测试推送已发送，请检查 iPhone 是否收到 Bark 通知");
    }
}
