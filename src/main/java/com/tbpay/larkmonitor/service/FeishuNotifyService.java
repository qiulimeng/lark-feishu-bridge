package com.tbpay.larkmonitor.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tbpay.larkmonitor.config.BridgeConfig;
import com.tbpay.larkmonitor.model.LarkNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 推送通知服务
 * 支持：Bark（iPhone）、Server酱（微信）、飞书自定义机器人（可同时启用）
 */
@Service
public class FeishuNotifyService {

    private static final Logger log = LoggerFactory.getLogger(FeishuNotifyService.class);
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss");

    private final BridgeConfig config;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ScheduledExecutorService urgentScheduler =
            Executors.newScheduledThreadPool(2);

    public FeishuNotifyService(BridgeConfig config, ObjectMapper objectMapper) {
        this.config = config;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * 推送 Lark 通知到已配置的渠道（Bark / WxPusher，可同时推送）
     * 若发送人在重要联系人列表中，则连续推送 urgentRepeatCount 次
     */
    public void sendLarkNotification(LarkNotification notification) {
        String time = LocalDateTime.now().format(FORMATTER);

        // 检查是否为重要联系人
        int repeatCount = matchesImportantSender(notification)
                ? config.getLark().getUrgentRepeatCount()
                : 1;
        long intervalMs = config.getLark().getUrgentRepeatIntervalMs();

        if (repeatCount > 1) {
            log.info("重要联系人触发！将连续推送 {} 次，间隔 {}ms，来源={}",
                    repeatCount, intervalMs, notification.getSource());
        }

        for (int i = 0; i < repeatCount; i++) {
            final int round = i + 1;
            final String roundTag = repeatCount > 1 ? "(" + round + "/" + repeatCount + ")" : "";
            urgentScheduler.schedule(() -> pushOnce(notification, time, roundTag),
                    (long) i * intervalMs, TimeUnit.MILLISECONDS);
        }

        // ── 飞书推送（暂时关闭）────────────────────
//        if (!config.getFeishu().getWebhookUrl().isBlank()) {
//            sendFeishuCard(notification, time);
//        }
    }

    /** 判断消息来源是否匹配重要联系人（模糊匹配，忽略大小写） */
    private boolean matchesImportantSender(LarkNotification notification) {
        List<String> importantSenders = config.getLark().getImportantSenders();
        if (importantSenders == null || importantSenders.isEmpty()) return false;
        String target = (notification.getSenderName() + " " + notification.getSource()).toLowerCase();
        return importantSenders.stream()
                .filter(s -> s != null && !s.isBlank())
                .anyMatch(s -> target.contains(s.toLowerCase()));
    }

    /** 单次推送到所有已配置渠道 */
    private void pushOnce(LarkNotification notification, String time, String roundTag) {
        // ── Bark 推送 ──────────────────────────────
        if (!config.getBark().getKey().isBlank()) {
            sendBark(notification, time, roundTag);
        } else {
            log.warn("Bark key 未配置，跳过 Bark 推送");
        }

        // ── WxPusher 微信推送 ──────────────────────
        if (!config.getWxPusher().getAppToken().isBlank()
                && !config.getWxPusher().getUids().isBlank()) {
            sendWxPusher(notification, time, roundTag);
        }

        // ── 飞书机器人推送 ─────────────────────────
        if (!config.getFeishu().getWebhookUrl().isBlank()) {
            sendFeishuCard(notification, time, roundTag);
        }
    }

    // ======================== Bark 推送 ========================

    private void sendBark(LarkNotification notification, String time, String roundTag) {
        try {
            BridgeConfig.Bark barkCfg = config.getBark();
            String prefix = barkCfg.getTitlePrefix();

            // 标题：[Lark消息提醒] 发送人 (n/10)
            String title = prefix + " " + notification.getSenderName()
                    + (roundTag.isEmpty() ? "" : " " + roundTag);

            // 正文：来源 + 内容 + 时间
            String body = String.format("[%s]\n%s\n%s",
                    notification.getSource(),
                    notification.getContent(),
                    time);

            // 构建请求体 JSON（POST 方式，支持更多参数）
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("device_key", barkCfg.getKey());
            payload.put("title", title);
            payload.put("body", body);
            payload.put("sound", barkCfg.getSound());
            payload.put("level", barkCfg.getLevel());
            payload.put("group", barkCfg.getGroup());
            payload.put("autoCopy", barkCfg.isAutoCopy() ? 1 : 0);
            payload.put("badge", 1);

            String url = barkCfg.getServer().replaceAll("/$", "") + "/push";
            String json = objectMapper.writeValueAsString(payload);

            log.info("推送 Bark 通知: title={}", title);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .timeout(Duration.ofSeconds(15))
                    .build();

            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            log.info("Bark 推送结果: status={}, body={}", resp.statusCode(), resp.body());

        } catch (Exception e) {
            log.error("Bark 推送失败", e);
        }
    }

    // ======================== WxPusher 微信推送 ========================

    private void sendWxPusher(LarkNotification notification, String time, String roundTag) {
        try {
            BridgeConfig.WxPusher cfg = config.getWxPusher();
            String title = cfg.getTitlePrefix() + " " + notification.getSenderName()
                    + (roundTag.isEmpty() ? "" : " " + roundTag);

            // WxPusher 支持 HTML 正文
            String content = String.format(
                    "<h4>%s</h4><p><b>来源：</b>%s</p><p><b>消息：</b>%s</p><p><b>时间：</b>%s</p>",
                    title,
                    notification.getSource(),
                    notification.getContent().replace("\n", "<br/>"),
                    time);

            // 将逗号分隔的 UID 转为 JSON 数组
            List<String> uidList = Arrays.stream(cfg.getUids().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("appToken", cfg.getAppToken());
            payload.put("content", content);
            payload.put("summary", title);       // 微信消息列表里显示的摘要
            payload.put("contentType", 2);        // 2 = HTML
            payload.put("uids", uidList);

            String json = objectMapper.writeValueAsString(payload);
            log.info("推送 WxPusher(微信) 通知: title={}", title);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://wxpusher.zjiecode.com/api/send/message"))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .timeout(Duration.ofSeconds(15))
                    .build();

            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            log.info("WxPusher推送结果: status={}, body={}", resp.statusCode(), resp.body());

        } catch (Exception e) {
            log.error("WxPusher推送失败", e);
        }
    }

    // ======================== 飞书推送 ========================

    private void sendFeishuCard(LarkNotification notification, String time, String roundTag) {
        try {
            String webhookUrl = config.getFeishu().getWebhookUrl();
            String prefix = config.getFeishu().getTitlePrefix();

            Map<String, Object> body = new LinkedHashMap<>();

            String secret = config.getFeishu().getSecret();
            if (secret != null && !secret.isBlank()) {
                long ts = System.currentTimeMillis() / 1000;
                body.put("timestamp", String.valueOf(ts));
                body.put("sign", computeSign(ts, secret));
            }

            body.put("msg_type", "interactive");

            Map<String, Object> card = new LinkedHashMap<>();
            card.put("config", Map.of("wide_screen_mode", true));

            // 标题（带轮次标记）
            String titleText = prefix + " " + notification.getSenderName()
                    + (roundTag.isEmpty() ? "" : " " + roundTag);
            Map<String, Object> titleMap = new LinkedHashMap<>();
            titleMap.put("tag", "plain_text");
            titleMap.put("content", titleText);
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("title", titleMap);
            header.put("template", "orange");
            card.put("header", header);

            // 字段行
            List<Map<String, Object>> elements = new ArrayList<>();
            elements.add(fieldRow(
                    "发送人", notification.getSenderName(),
                    "来源",   notification.getSource()
            ));
            elements.add(fieldRow("时间", time, " ", " "));
            elements.add(contentBlock(notification.getContent()));
            card.put("elements", elements);

            body.put("card", card);

            String json = objectMapper.writeValueAsString(body);
            log.info("推送飞书通知: title={}", titleText);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(webhookUrl))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .timeout(Duration.ofSeconds(15))
                    .build();

            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            log.info("飞书推送结果: status={}, body={}", resp.statusCode(), resp.body());

        } catch (Exception e) {
            log.error("飞书推送失败", e);
        }
    }

    // ======================== 工具方法 ========================

    private Map<String, Object> fieldRow(String l1, String v1, String l2, String v2) {
        Map<String, Object> div = new LinkedHashMap<>();
        div.put("tag", "div");
        div.put("fields", List.of(buildField(l1, v1), buildField(l2, v2)));
        return div;
    }

    private Map<String, Object> buildField(String label, String value) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("is_short", true);
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "lark_md");
        text.put("content", "**" + label + "**\n" + (value != null ? value : "-"));
        f.put("text", text);
        return f;
    }

    private Map<String, Object> contentBlock(String text) {
        Map<String, Object> div = new LinkedHashMap<>();
        div.put("tag", "div");
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("tag", "lark_md");
        String display = text != null ? text : "-";
        if (display.length() > 500) display = display.substring(0, 500) + "...";
        t.put("content", "**消息内容**\n" + display);
        div.put("text", t);
        return div;
    }

    private String computeSign(long timestamp, String secret) throws Exception {
        String content = timestamp + "\n" + secret;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] bytes = mac.doFinal(content.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(bytes);
    }
}
