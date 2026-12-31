package burpshot;

import burp.api.montoya.ui.UserInterface;

import javax.swing.*;
import java.awt.*;
import java.io.File;

/** The "BurpShot" suite tab shown inside Burp: connection status, port control and copy-paste hints. */
final class BurpShotTab {
    interface Controller {
        int port();
        boolean listening();
        String lastError();
        int applyPort(int port);
        String mcpCommand();
        String burpVersion();
        long pid();
        boolean screenRecording();
        boolean requestScreenRecording();
    }

    private final Controller controller;
    private final JPanel root = new JPanel(new BorderLayout(0, 10));
    private final JLabel statusLabel = new JLabel(" ");
    private final JTextArea infoArea = new JTextArea();
    private final JTextField portField = new JTextField(7);
    private final JLabel hintLabel = new JLabel(" ");

    BurpShotTab(UserInterface ui, Controller controller) {
        this.controller = controller;
        root.setBorder(BorderFactory.createEmptyBorder(16, 16, 16, 16));

        JLabel title = new JLabel("BurpShot — MCP 截图 / 发包桥接");
        title.setFont(title.getFont().deriveFont(Font.BOLD, title.getFont().getSize2D() + 4f));
        JLabel subtitle = new JLabel("让 AI 通过 MCP 操控 Burp（Repeater 发包、HTTP 历史查询、整窗真实截图），Burp 窗口在后台或被遮挡时同样可用。");
        JPanel head = new JPanel(new GridLayout(2, 1, 0, 4));
        head.add(title);
        head.add(subtitle);

        statusLabel.setFont(statusLabel.getFont().deriveFont(Font.BOLD));
        infoArea.setEditable(false);
        infoArea.setLineWrap(true);
        infoArea.setWrapStyleWord(true);
        infoArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        infoArea.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        JScrollPane scroll = new JScrollPane(infoArea);
        scroll.setBorder(BorderFactory.createLineBorder(new Color(128, 128, 128, 70)));

        JPanel center = new JPanel(new BorderLayout(0, 8));
        center.add(statusLabel, BorderLayout.NORTH);
        center.add(scroll, BorderLayout.CENTER);

        JButton apply = new JButton("应用端口并重启监听");
        JButton refresh = new JButton("刷新");
        JButton copyCmd = new JButton("复制 MCP 启动命令");
        JButton askScreen = new JButton("请求屏幕录制权限");
        apply.addActionListener(e -> onApply());
        refresh.addActionListener(e -> refresh());
        askScreen.setEnabled(MacWindows.available());
        askScreen.addActionListener(e -> {
            boolean granted = controller.requestScreenRecording();
            refresh();
            hintLabel.setText(granted ? "已获得屏幕录制权限" : "已发起权限请求：请在 系统设置 → 隐私与安全性 → 录屏与系统录音 中勾选本应用，然后重启应用");
        });
        copyCmd.addActionListener(e -> {
            try {
                Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new java.awt.datatransfer.StringSelection(controller.mcpCommand()), null);
                hintLabel.setText("已复制到剪贴板");
            } catch (Exception ex) {
                hintLabel.setText("复制失败: " + ex.getMessage());
            }
        });
        JPanel south = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        south.add(new JLabel("监听端口:"));
        south.add(portField);
        south.add(apply);
        south.add(refresh);
        south.add(copyCmd);
        south.add(askScreen);
        south.add(hintLabel);

        root.add(head, BorderLayout.NORTH);
        root.add(center, BorderLayout.CENTER);
        root.add(south, BorderLayout.SOUTH);

        refresh();
        ui.applyThemeToComponent(root);
    }

    JComponent component() { return root; }

    private void onApply() {
        String t = portField.getText().trim();
        int p;
        try { p = Integer.parseInt(t); } catch (NumberFormatException e) { hintLabel.setText("端口必须是数字 (1024-65535)"); return; }
        if (p < 1024 || p > 65535) { hintLabel.setText("端口必须在 1024-65535 之间"); return; }
        int actual = controller.applyPort(p);
        if (actual > 0) hintLabel.setText(actual == p ? "已重启监听" : "端口 " + p + " 被占用，已改用 " + actual);
        else hintLabel.setText("启动失败: " + controller.lastError());
        refresh();
    }

    void refresh() {
        if (!controller.listening()) portField.setText(String.valueOf(controller.port()));
        else portField.setText(String.valueOf(controller.port()));
        boolean up = controller.listening();
        statusLabel.setText(up
                ? "● 正在监听  http://127.0.0.1:" + controller.port() + "    (PID " + controller.pid() + ")"
                : "○ 未监听 — " + controller.lastError());
        statusLabel.setForeground(up ? new Color(0x2e, 0x9e, 0x4f) : new Color(0xc0, 0x39, 0x2b));
        String base = "http://127.0.0.1:" + controller.port();
        StringBuilder sb = new StringBuilder();
        sb.append("Burp 版本: ").append(controller.burpVersion()).append('\n');
        sb.append("MCP 端点 (Streamable HTTP，推荐): ").append(base).append("/mcp\n");
        sb.append("MCP 端点 (legacy SSE)          : ").append(base).append("/sse\n");
        sb.append("状态 / REST 调试               : ").append(base).append("/status\n");
        sb.append("stdio 桥接 (仅 stdio 客户端用)  : ").append(controller.mcpCommand()).append("\n");
        sb.append("截图默认输出目录               : ").append(new File(System.getProperty("user.home"), "BurpShot/screenshots").getAbsolutePath()).append('\n');
        sb.append("运行文件                       : ").append(new File(System.getProperty("user.home"), ".burpshot/runtime.json").getAbsolutePath()).append('\n');
        sb.append('\n');
        sb.append("MCP 客户端接入示例:\n");
        sb.append("  Claude Code (HTTP，无额外进程): claude mcp add --transport http burpshot ").append(base).append("/mcp\n");
        sb.append("  ARTEX (Streamable HTTP):       传输方式 http, URL ").append(base).append("/mcp\n");
        sb.append("  ARTEX (legacy SSE):            传输方式 sse,  URL ").append(base).append("/sse\n");
        sb.append("  任意 stdio-only 客户端:         命令 ").append(controller.mcpCommand()).append('\n');
        sb.append('\n');
        sb.append("MCP 工具: burp_status, burp_send_http, burp_repeater_send, burp_editor_scroll, burp_screenshot, burp_ui, burp_http_history, burp_browser_screenshot\n");
        sb.append("浏览器窗口截图(mode=window) 屏幕录制权限: ")
                .append(!MacWindows.available()
                        ? "不适用（非 macOS：window 模式仅支持 macOS，请用 burp_browser_screenshot mode=page 或 burp_screenshot）"
                        : (controller.screenRecording() ? "已授权" : "未授权 — 系统设置 → 隐私与安全性 → 录屏与系统录音 勾选本应用后重启（或改用 mode=page）"))
                .append('\n');
        sb.append('\n');
        sb.append("HTTP REST 调试接口（仅 127.0.0.1，无浏览器跨域风险）:\n");
        sb.append("  GET  ").append(base).append("/status\n");
        sb.append("  GET  ").append(base).append("/ui/tabs\n");
        sb.append("  POST ").append(base).append("/ui/select            {\"tool\":\"repeater\"}\n");
        sb.append("  GET  ").append(base).append("/ui/repeater/tabs\n");
        sb.append("  POST ").append(base).append("/ui/repeater/select   {\"tab\":\"标签名\"}\n");
        sb.append("  GET  ").append(base).append("/ui/tree?filter=发送&depth=12\n");
        sb.append("  GET  ").append(base).append("/ui/windows\n");
        sb.append("  POST ").append(base).append("/http/send           {\"raw\":\"GET / HTTP/1.1\\r\\nHost: ...\\r\\n\\r\\n\"}\n");
        sb.append("  POST ").append(base).append("/repeater/send       {\"tab\":\"proof-1\",\"raw\":\"...\"}\n");
        sb.append("  POST ").append(base).append("/screenshot          {\"target\":\"window|tool|repeater_tab\",\"scale\":2,\"max_width\":1800}\n");
        sb.append("  POST ").append(base).append("/history             {\"url_contains\":\"...\",\"status\":\"200-299\",\"limit\":20}\n");
        sb.append("  POST ").append(base).append("/history/get         {\"index\":123}\n");
        sb.append("\n");
        sb.append("提示: 只需在 Burp 中加载这个 jar，MCP 与 REST 都在进程内提供，无需单独启动 server.py（server.py 仅作为 stdio-only 客户端的可选桥接）。\n");
        infoArea.setText(sb.toString());
        infoArea.setCaretPosition(0);
    }
}
