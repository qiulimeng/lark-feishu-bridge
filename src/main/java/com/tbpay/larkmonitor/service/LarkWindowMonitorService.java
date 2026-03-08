package com.tbpay.larkmonitor.service;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.*;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import com.tbpay.larkmonitor.config.BridgeConfig;
import com.tbpay.larkmonitor.model.LarkNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Lark 消息监控服务
 *
 * <p>流程：
 * <ol>
 *   <li>SetWinEventHook 实时监听 Lark 进程的窗口显示事件</li>
   *   <li>检测到通知弹窗后，立即用 Windows GDI BitBlt 截图（headless 兼容）</li>
 *   <li>通过常驻 PowerShell 进程调用 Windows.Media.Ocr 识别文字</li>
 *   <li>将识别结果推送到 Bark</li>
 *   <li>主窗口标题未读数变化（"Lark (N)"）作为兜底</li>
 * </ol>
 * </p>
 */
@Service
public class LarkWindowMonitorService {

    private static final Logger log = LoggerFactory.getLogger(LarkWindowMonitorService.class);


    private static final int EVENT_OBJECT_SHOW       = 0x8002;
    private static final int EVENT_OBJECT_NAMECHANGE = 0x800C;
    private static final int WINEVENT_OUTOFCONTEXT   = 0x0002;
    private static final int OBJID_WINDOW            = 0;
    private static final int MAIN_WINDOW_MIN_SIZE    = 800;

    private final BridgeConfig        config;
    private final FeishuNotifyService feishuNotifyService;

    private final Set<String>   processedKeys = Collections.synchronizedSet(new LinkedHashSet<>());
    private final Deque<String> keyOrder      = new ArrayDeque<>();

    private volatile String lastMainTitle   = "";
    private volatile int    lastUnreadCount = -1;
    private volatile int    larkPid         = -1;
    private volatile long   lastPidCheck    = 0;

    private volatile WinNT.HANDLE eventHook;
    private Thread                hookThread;

    /** 常驻 PowerShell 进程（预热好 Windows.Media.Ocr） */
    private Process        psProcess;
    private PrintWriter    psWriter;
    private BufferedReader psReader;
    private final Object   psLock = new Object();

    /** 截图 + OCR 异步线程（不阻塞 WinEvent 消息循环） */
    private final ExecutorService ocrExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "lark-ocr");
        t.setDaemon(true);
        return t;
    });

    public LarkWindowMonitorService(BridgeConfig config, FeishuNotifyService feishuNotifyService) {
        this.config = config;
        this.feishuNotifyService = feishuNotifyService;
    }

    @PostConstruct
    public void start() {
        if (config.getLark().isCdpEnabled()) {
            log.info("CDP 模式已启用，跳过 MSAA 窗口监控");
            return;
        }
        // PowerShell Add-Type（编译 C#）需要数十秒，放在后台线程避免阻塞 Spring 启动
        Thread initThread = new Thread(() -> {
            startPowerShellOcr();
            hookThread = new Thread(this::runHookLoop, "lark-winevent-hook");
            hookThread.setDaemon(true);
            hookThread.start();
            log.info("Lark 窗口事件监听已启动");
        }, "lark-init");
        initThread.setDaemon(true);
        initThread.start();
    }

    @PreDestroy
    public void stop() {
        ocrExecutor.shutdownNow();
        if (eventHook != null) ExtUser32.INSTANCE.UnhookWinEvent(eventHook);
        if (hookThread != null) hookThread.interrupt();
        shutdownPs();
    }

    // ======================== 常驻 PowerShell MSAA ========================

    /**
     * 启动常驻 PowerShell，预加载 MSAA（Microsoft Active Accessibility）。
     * 后续通过 stdin 传 hwnd（long），从 stdout 读通知文本。
     * MSAA 是比 UIA 更底层的可访问性 API，Electron/Chromium 通常不会关闭它。
     */
    private void startPowerShellOcr() {
        // 用拼接而不是文本块，确保 PowerShell here-string 的 '@ 严格在行首（列0）
        // 否则 Java 文本块的缩进会导致 PowerShell 语法错误并静默退出
        String cs =
            "using System;\n" +
            "using System.Runtime.InteropServices;\n" +
            "using Accessibility;\n" +
            "using System.Collections.Generic;\n" +
            "public class MsaaHelper {\n" +
            "    [DllImport(\"oleacc.dll\")]\n" +
            "    public static extern int AccessibleObjectFromWindow(\n" +
            "        IntPtr hwnd, uint dwId, ref System.Guid riid,\n" +
            "        [MarshalAs(UnmanagedType.Interface)] out IAccessible ppvObject);\n" +
            "    public const uint OBJID_CLIENT = 0xFFFFFFFC;\n" +
            "    public static readonly System.Guid IID_IAccessible =\n" +
            "        new System.Guid(\"{618736E0-3C3D-11CF-810C-00AA00389B71}\");\n" +
            "    public static System.Collections.Generic.List<string> Extract(long hwndLong) {\n" +
            "        var texts = new System.Collections.Generic.List<string>();\n" +
            "        var hwnd = new IntPtr(hwndLong);\n" +
            "        System.Guid guid = IID_IAccessible;\n" +
            "        IAccessible acc;\n" +
            "        int hr = AccessibleObjectFromWindow(hwnd, OBJID_CLIENT, ref guid, out acc);\n" +
            "        if (hr == 0 && acc != null) Traverse(acc, texts, 0);\n" +
            "        return texts;\n" +
            "    }\n" +
            "    static void Traverse(IAccessible acc, System.Collections.Generic.List<string> texts, int depth) {\n" +
            "        if (depth > 12 || acc == null) return;\n" +
            "        try { string n = acc.get_accName(0) as string;\n" +
            "              if (!string.IsNullOrWhiteSpace(n) && n.Length < 500) texts.Add(n.Trim()); } catch {}\n" +
            "        try { string v = acc.get_accValue(0) as string;\n" +
            "              if (!string.IsNullOrWhiteSpace(v) && v.Length < 500) texts.Add(v.Trim()); } catch {}\n" +
            "        try { int cnt = System.Math.Min(acc.accChildCount, 50);\n" +
            "              for (int i = 1; i <= cnt; i++) {\n" +
            "                  try { var c = acc.get_accChild(i) as IAccessible;\n" +
            "                        if (c != null) Traverse(c, texts, depth + 1); } catch {} }\n" +
            "        } catch {}\n" +
            "    }\n" +
            "}\n";

        // 脚本中 '@ 必须在列0，因此用字符串拼接保证格式正确
        String script =
            "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n" +
            "Add-Type @'\n" +
            cs +
            "'@ -ReferencedAssemblies Accessibility\n" +
            "Write-Host 'READY'\n" +
            "[Console]::Out.Flush()\n" +
            "while ($true) {\n" +
            "    $hwndStr = [Console]::In.ReadLine()\n" +
            "    if ($null -eq $hwndStr -or $hwndStr -eq 'quit') { break }\n" +
            "    try {\n" +
            "        $hwndLong = [long]::Parse($hwndStr.Trim())\n" +
            "        $texts    = [MsaaHelper]::Extract($hwndLong)\n" +
            "        Write-Host '---BEGIN---'\n" +
            "        foreach ($t in $texts) { Write-Host $t }\n" +
            "        Write-Host '---END---'\n" +
            "    } catch {\n" +
            "        Write-Host '---BEGIN---'\n" +
            "        Write-Host ('MSAA_ERR:' + $_.ToString())\n" +
            "        Write-Host '---END---'\n" +
            "    }\n" +
            "    [Console]::Out.Flush()\n" +
            "}\n";

        try {
            // 写入临时 .ps1 文件，用 -File 执行，避免 -Command 下的引号/缩进问题
            Path scriptFile = Files.createTempFile("lark_msaa_", ".ps1");
            Files.writeString(scriptFile, script, StandardCharsets.UTF_8);
            scriptFile.toFile().deleteOnExit();

            ProcessBuilder pb = new ProcessBuilder(
                    "powershell", "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass",
                    "-File", scriptFile.toString());
            pb.redirectErrorStream(false);
            psProcess = pb.start();
            psWriter  = new PrintWriter(new OutputStreamWriter(psProcess.getOutputStream(), "UTF-8"), true);
            psReader  = new BufferedReader(new InputStreamReader(psProcess.getInputStream(), "UTF-8"));

            // 等待 READY，最多 90 秒（Add-Type 编译 C# 首次可能较慢）
            long deadline = System.currentTimeMillis() + 90_000;
            String ready = null;
            while (System.currentTimeMillis() < deadline) {
                if (psReader.ready()) { ready = psReader.readLine(); break; }
                Thread.sleep(200);
            }
            if ("READY".equals(ready)) {
                log.info("常驻 PowerShell MSAA 引擎预热完成");
            } else {
                log.warn("PowerShell MSAA 初始化响应异常（ready={}）", ready);
            }
        } catch (Exception e) {
            log.error("启动 PowerShell MSAA 进程失败", e);
        }
    }

    private void shutdownPs() {
        try { if (psWriter  != null) psWriter.println("quit"); } catch (Exception ignored) {}
        try { if (psProcess != null) psProcess.destroyForcibly(); } catch (Exception ignored) {}
    }

    /**
     * 通过 MSAA 读取指定窗口的文本列表（无需截图）
     */
    private java.util.List<String> readViaMsaa(long hwndVal) {
        synchronized (psLock) {
            if (psProcess == null || !psProcess.isAlive()) {
                log.warn("PowerShell MSAA 进程退出，重启中...");
                startPowerShellOcr();
                if (psProcess == null) return java.util.List.of();
            }
            try {
                psWriter.println(hwndVal);

                java.util.List<String> result = new ArrayList<>();
                long deadline = System.currentTimeMillis() + 4000;
                boolean inBlock = false;

                while (System.currentTimeMillis() < deadline) {
                    if (!psReader.ready()) { Thread.sleep(20); continue; }
                    String line = psReader.readLine();
                    if (line == null) break;
                    if ("---BEGIN---".equals(line)) { inBlock = true;  continue; }
                    if ("---END---".equals(line))   { break; }
                    if (inBlock && !line.isBlank()) {
                        if (line.startsWith("MSAA_ERR:")) {
                            log.warn("MSAA 错误: {}", line);
                        } else {
                            result.add(line.trim());
                        }
                    }
                }
                return result;
            } catch (Exception e) {
                log.error("MSAA 调用失败", e);
                return java.util.List.of();
            }
        }
    }

    // ======================== WinEvent 钩子循环 ========================

    private void runHookLoop() {
        ExtUser32.WinEventProc proc = (hHook, event, hwnd, idObject, idChild, thread, time) -> {
            try {
                if (idObject != OBJID_WINDOW || hwnd == null) return;
                int pid = getLarkPid();
                if (pid <= 0) return;
                IntByReference pidRef = new IntByReference();
                User32.INSTANCE.GetWindowThreadProcessId(hwnd, pidRef);
                if (pidRef.getValue() != pid) return;

                if (event == EVENT_OBJECT_SHOW) {
                    if (isNotificationWindow(hwnd)) {
                        long hwndVal = Pointer.nativeValue(hwnd.getPointer());
                        // 异步读取，不阻塞消息循环
                        ocrExecutor.submit(() -> processWindow(hwnd, hwndVal));
                    }
                } else if (event == EVENT_OBJECT_NAMECHANGE) {
                    onWindowNameChange(hwnd);
                }
            } catch (Exception ignored) {}
        };

        eventHook = ExtUser32.INSTANCE.SetWinEventHook(
                EVENT_OBJECT_SHOW, EVENT_OBJECT_NAMECHANGE,
                null, proc, 0, 0, WINEVENT_OUTOFCONTEXT);

        if (eventHook == null) { log.error("SetWinEventHook 注册失败"); return; }
        log.info("WinEventHook 注册成功，开始实时监听 Lark 窗口事件");

        WinUser.MSG msg = new WinUser.MSG();
        while (User32.INSTANCE.GetMessage(msg, null, 0, 0) != 0) {
            User32.INSTANCE.TranslateMessage(msg);
            User32.INSTANCE.DispatchMessage(msg);
        }
    }

    // ======================== 通知窗口检测 ========================

    /** 判断 hwnd 是否是 Lark 通知弹窗（小窗口，非主窗口） */
    private boolean isNotificationWindow(WinDef.HWND hwnd) {
        WinDef.RECT rect = new WinDef.RECT();
        User32.INSTANCE.GetWindowRect(hwnd, rect);
        int width  = rect.right  - rect.left;
        int height = rect.bottom - rect.top;
        if (width <= 0 || height <= 0) return false;
        if (width >= MAIN_WINDOW_MIN_SIZE && height >= MAIN_WINDOW_MIN_SIZE) return false;

        char[] classBuf = new char[128];
        User32.INSTANCE.GetClassName(hwnd, classBuf, 128);
        String className = Native.toString(classBuf);
        if (className.startsWith("SoPY") || className.startsWith("Sogou")
                || className.equals("IME") || className.contains("MSCTFIME")
                || className.contains("StatusTray") || className.contains("Tray")) {
            return false;
        }

        long hwndVal = Pointer.nativeValue(hwnd.getPointer());
        if (!addToProcessed("hwnd-" + hwndVal)) return false;

        log.info("[通知弹窗] class='{}' size={}x{} hwnd={}", className, width, height, hwndVal);
        return true;
    }

    /**
     * 通知弹窗出现后，等待短暂渲染，再用 MSAA 读取文本并推送。
     */
    private void processWindow(WinDef.HWND hwnd, long hwndVal) {
        try {
            // 等待 Chromium 渲染完成（通常 150-300ms）
            Thread.sleep(200);

            java.util.List<String> texts = readViaMsaa(hwndVal);
            log.info("[MSAA结果] hwnd={} texts={}", hwndVal, texts);

            if (texts.isEmpty()) {
                log.warn("MSAA 未读取到文字，hwnd={}", hwndVal);
                return;
            }

            String combined  = String.join("\n", texts).trim();
            String dedupeKey = Integer.toHexString(combined.hashCode());
            if (!addToProcessed(dedupeKey)) return;

            log.info("捕获通知内容: {}", combined);
            LarkNotification notification = parseTexts(texts, combined, dedupeKey);
            feishuNotifyService.sendLarkNotification(notification);
        } catch (Exception e) {
            log.error("处理通知窗口失败", e);
        }
    }

    // ======================== 主窗口标题兜底 ========================

    private void onWindowNameChange(WinDef.HWND hwnd) {
        char[] buf = new char[256];
        User32.INSTANCE.GetWindowText(hwnd, buf, 256);
        String title = Native.toString(buf);
        if (title.isBlank() || !title.startsWith("Lark")) return;
        if (title.equals(lastMainTitle)) return;
        lastMainTitle = title;

        int count = parseUnreadCount(title);
        if (count <= 0) { lastUnreadCount = 0; return; }

        if (count > lastUnreadCount) {
            lastUnreadCount = count;
            String dedupeKey = "title-" + title.hashCode();
            if (!addToProcessed(dedupeKey)) return;
            log.info("Lark 未读数变化: {}", title);
            feishuNotifyService.sendLarkNotification(
                    LarkNotification.builder()
                            .senderName("Lark")
                            .content("你有 " + count + " 条未读消息，请查看 Lark")
                            .source("未读提醒")
                            .dedupeKey(dedupeKey)
                            .capturedAt(System.currentTimeMillis())
                            .build());
        } else {
            lastUnreadCount = count;
        }
    }

    // ======================== 工具方法 ========================

    private int parseUnreadCount(String title) {
        int s = title.lastIndexOf('('), e = title.lastIndexOf(')');
        if (s < 0 || e <= s) return 0;
        try { return Integer.parseInt(title.substring(s + 1, e).trim()); }
        catch (NumberFormatException ex) { return 0; }
    }

    private LarkNotification parseTexts(java.util.List<String> texts, String combined, String dedupeKey) {
        // 只过滤单字符噪音，保留数字（消息内容可能就是纯数字）
        java.util.List<String> meaningful = texts.stream()
                .filter(t -> t.length() > 1)
                .toList();
        String senderName, content, source = "Lark";
        if (meaningful.size() >= 2) {
            senderName = meaningful.get(0);
            content    = String.join("\n", meaningful.subList(1, meaningful.size()));
        } else if (meaningful.size() == 1) {
            senderName = meaningful.get(0);
            content    = combined;
        } else {
            senderName = "Lark";
            content    = combined;
        }
        if (senderName.contains("[") && senderName.contains("]")) {
            int s = senderName.lastIndexOf('['), e = senderName.lastIndexOf(']');
            if (e > s) {
                source     = "群聊：" + senderName.substring(s + 1, e);
                senderName = senderName.substring(0, s).trim();
            }
        }
        return LarkNotification.builder()
                .senderName(senderName).content(content).source(source)
                .dedupeKey(dedupeKey).capturedAt(System.currentTimeMillis())
                .build();
    }

    private int getLarkPid() {
        long now = System.currentTimeMillis();
        if (now - lastPidCheck < 5000 && larkPid > 0) return larkPid;
        lastPidCheck = now;
        String target = config.getLark().getProcessName().toLowerCase();
        WinNT.HANDLE snap = Kernel32.INSTANCE.CreateToolhelp32Snapshot(
                Tlhelp32.TH32CS_SNAPPROCESS, new WinDef.DWORD(0));
        if (snap == WinBase.INVALID_HANDLE_VALUE) return -1;
        try {
            Tlhelp32.PROCESSENTRY32.ByReference entry = new Tlhelp32.PROCESSENTRY32.ByReference();
            if (!Kernel32.INSTANCE.Process32First(snap, entry)) return -1;
            do {
                if (Native.toString(entry.szExeFile).toLowerCase().equals(target)) {
                    larkPid = entry.th32ProcessID.intValue();
                    return larkPid;
                }
            } while (Kernel32.INSTANCE.Process32Next(snap, entry));
        } finally {
            Kernel32.INSTANCE.CloseHandle(snap);
        }
        larkPid = -1;
        return -1;
    }

    private boolean addToProcessed(String key) {
        synchronized (processedKeys) {
            if (processedKeys.contains(key)) return false;
            processedKeys.add(key);
            keyOrder.addLast(key);
            int limit = config.getLark().getDedupeSize();
            while (keyOrder.size() > limit) processedKeys.remove(keyOrder.pollFirst());
            return true;
        }
    }

    // ======================== JNA 扩展接口 ========================

    interface ExtUser32 extends StdCallLibrary {
        ExtUser32 INSTANCE = Native.load("user32", ExtUser32.class);

        interface WinEventProc extends StdCallLibrary.StdCallCallback {
            void callback(WinNT.HANDLE hHook, int event, WinDef.HWND hwnd,
                          int idObject, int idChild, int dwEventThread, int dwmsEventTime);
        }

        WinNT.HANDLE SetWinEventHook(int eventMin, int eventMax,
                                      WinDef.HMODULE hmodWinEventProc,
                                      WinEventProc pfnWinEventProc,
                                      int idProcess, int idThread, int dwFlags);

        boolean UnhookWinEvent(WinNT.HANDLE hWinEventHook);
    }
}
