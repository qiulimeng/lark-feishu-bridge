package com.tbpay.larkmonitor.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tbpay.larkmonitor.config.BridgeConfig;
import com.tbpay.larkmonitor.model.LarkNotification;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * 通过 Chromium DevTools Protocol (CDP) 读取 Lark 通知内容。
 *
 * <p>使用前提：以 --remote-debugging-port=9222 启动 Lark：
 * <ol>
 *   <li>找到 Lark 的桌面快捷方式，右键 → 属性</li>
 *   <li>在「目标」末尾追加一个空格和 {@code --remote-debugging-port=9222}</li>
 *   <li>通过该快捷方式重新启动 Lark</li>
 * </ol>
 *
 * <p>原理：CDP 协议暴露了 /json 列表接口，枚举所有 Chromium 页面；
 * 当发现新的通知弹窗页（小窗口），用 WebSocket 向该页面发送
 * {@code Runtime.evaluate} 命令，读取 {@code document.body.innerText}，
 * 从而获得通知内容——完全不依赖截图或 OCR。
 */
@Service
@RequiredArgsConstructor
public class LarkCdpService {

    private static final Logger log = LoggerFactory.getLogger(LarkCdpService.class);

    private final BridgeConfig          config;
    private final FeishuNotifyService   feishuNotifyService;
    private final ObjectMapper          mapper = new ObjectMapper();

    private final HttpClient            httpClient  = HttpClient.newHttpClient();
    private final Set<String>           knownIds    = ConcurrentHashMap.newKeySet();
    private final Set<String>           dedupeCache = Collections.synchronizedSet(new LinkedHashSet<>());

    private ScheduledExecutorService    pollScheduler;
    private ExecutorService             pageExecutor;

    @PostConstruct
    public void start() {
        if (!config.getLark().isCdpEnabled()) {
            log.info("CDP 方案未启用（bridge.lark.cdp-enabled=false），跳过");
            return;
        }
        pageExecutor  = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "cdp-page");
            t.setDaemon(true);
            return t;
        });
        pollScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cdp-poll");
            t.setDaemon(true);
            return t;
        });
        pollScheduler.scheduleAtFixedRate(this::pollPages, 1, 2, TimeUnit.SECONDS);
        log.info("CDP 监听已启动，轮询 localhost:{}/json", config.getLark().getCdpPort());
    }

    @PreDestroy
    public void stop() {
        if (pollScheduler != null) pollScheduler.shutdownNow();
        if (pageExecutor  != null) pageExecutor.shutdownNow();
    }

    // ──────────────────────────────────────────────────────────────────────────

    private void pollPages() {
        try {
            String jsonUrl = "http://127.0.0.1:" + config.getLark().getCdpPort() + "/json";
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(jsonUrl))
                    .timeout(Duration.ofSeconds(2))
                    .GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

            JsonNode pages = mapper.readTree(resp.body());
            Set<String> current = new HashSet<>();

            for (JsonNode page : pages) {
                String id    = page.path("id").asText();
                String type  = page.path("type").asText();
                String wsUrl = page.path("webSocketDebuggerUrl").asText();
                String title = page.path("title").asText();
                current.add(id);

                if ("page".equals(type) && !knownIds.contains(id) && !wsUrl.isBlank()) {
                    knownIds.add(id);
                    log.debug("[CDP] 新页面 id={} title={}", id, title);
                    pageExecutor.submit(() -> processPage(id, wsUrl));
                }
            }

            // 清理已关闭页面的缓存 id
            knownIds.retainAll(current);

        } catch (Exception ignored) {
            // Lark 未启动或 CDP 端口未开放，静默忽略
        }
    }

    private void processPage(String id, String wsUrl) {
        try {
            String text = fetchInnerText(wsUrl);
            if (text == null || text.isBlank()) return;

            text = text.trim();
            // 过滤：太短的文本（< 3 字符）或纯数字通常不是通知内容
            if (text.length() < 3) return;

            String dedupeKey = Integer.toHexString(text.hashCode());
            synchronized (dedupeCache) {
                if (dedupeCache.contains(dedupeKey)) return;
                if (dedupeCache.size() > 200) dedupeCache.clear();
                dedupeCache.add(dedupeKey);
            }

            log.info("[CDP通知] {}", text.replace("\n", " | "));

            // 解析：第一行通常是发件人，后续为内容
            String[] lines = text.split("\n");
            String sender  = lines[0].trim();
            String content = lines.length > 1
                    ? String.join("\n", Arrays.copyOfRange(lines, 1, lines.length)).trim()
                    : text;

            LarkNotification notification = LarkNotification.builder()
                    .senderName(sender)
                    .content(content)
                    .source("Lark (CDP)")
                    .dedupeKey(dedupeKey)
                    .capturedAt(System.currentTimeMillis())
                    .build();

            feishuNotifyService.sendLarkNotification(notification);

        } catch (Exception e) {
            log.debug("[CDP] 处理页面 {} 失败: {}", id, e.getMessage());
        }
    }

    /**
     * 通过 CDP WebSocket 向目标页面发送 Runtime.evaluate，
     * 返回 document.body.innerText 的文本内容。
     */
    private String fetchInnerText(String wsUrl) throws Exception {
        CompletableFuture<String> future = new CompletableFuture<>();

        String evalCmd = "{\"id\":1,\"method\":\"Runtime.evaluate\"," +
                "\"params\":{\"expression\":\"document.body ? document.body.innerText.trim() : ''\",\"returnByValue\":true}}";

        WebSocket ws = httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .buildAsync(URI.create(wsUrl), new WebSocket.Listener() {
                    private final StringBuilder buf = new StringBuilder();

                    @Override
                    public void onOpen(WebSocket webSocket) {
                        webSocket.sendText(evalCmd, true);
                        webSocket.request(1);
                    }

                    @Override
                    public CompletableFuture<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        buf.append(data);
                        if (last) {
                            try {
                                JsonNode root   = mapper.readTree(buf.toString());
                                JsonNode result = root.path("result").path("result");
                                String   value  = result.path("value").asText("");
                                future.complete(value);
                            } catch (Exception e) {
                                future.complete("");
                            }
                            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        future.completeExceptionally(error);
                    }
                })
                .get(3, TimeUnit.SECONDS);

        try {
            return future.get(4, TimeUnit.SECONDS);
        } finally {
            try { ws.abort(); } catch (Exception ignored) {}
        }
    }
}
