# BurpShot

在 Burp Suite 里**截图、发包、留证据**的 MCP 插件。在 Burp 里加载一个 jar，它就在 `127.0.0.1:17707` 直接提供 MCP 服务——Claude Code、ARTEX 等 MCP 客户端连上就能真实操作 Burp：往 Repeater 发包、点「发送」、滚动长文本、截图。

所有截图都是 Burp 真实界面（Burp 自己的 Swing 组件离屏渲染，或 macOS 窗口截图），不是画出来的图。**Burp 窗口在后台、被遮挡、最小化都能截。**

![Repeater 截图](samples/repeater-window.png)

## 能干什么

- **发包**：`burp_send_http` 用 Burp 引擎发原始 HTTP 请求；`burp_repeater_send` 把请求发到 Repeater 命名标签页、真实点击「发送」、等响应出来，`screenshot:true` 一步出证明图
- **截 Burp 界面**：`burp_screenshot` 截整窗 / 当前工具面板 / 单个 Repeater 标签页——纯离屏渲染，**不需要任何系统权限**
- **截 Burp 自带 Chromium 浏览器**：`burp_browser_screenshot`
  - `mode:"window"`（默认）：真实浏览器窗口，**带标签栏和 URL 地址栏**，`alert()` 弹窗也会截进整窗（需一次性授予 macOS 屏幕录制权限，见下）
  - `mode:"page"`：无头 Chromium 页面截图（无地址栏），不需要权限，无头 Linux 也能跑
- **滚动长文本**：`burp_editor_scroll` 把长请求/响应里的关键内容滚进可视区再截图，可选中高亮；滚动距离由 Agent 控制（行/页/像素/百分比），也可以按关键词自动定位（多处匹配有明确处理）。进程内操作，**不需要屏幕控制/辅助功能权限**
- **HTTP 历史**：`burp_http_history` 查询代理历史，选中某一条（配合 `burp_screenshot` 截历史证据图）
- **界面控制**：`burp_ui` 切工具页 / Repeater 标签页、点击控件等

| 浏览器窗口（带地址栏） | XSS alert 弹窗 + 整窗 |
|---|---|
| ![](samples/macos-browser-window.png) | ![](samples/macos-browser-alert.png) |
| **滚动到关键词并高亮** | **Repeater「页面渲染」** |
| ![](samples/editor-scroll-highlight.png) | ![](samples/repeater-render-tab.png) |

## 快速开始

**1. 加载插件**：Burp → 扩展 (Extensions) → 已安装 → 添加 → 类型选 **Java** → 选 `dist/burpshot-extension.jar`。
加载后出现 **BurpShot** 标签页，显示 `正在监听 http://127.0.0.1:17707`。

**2. 连接 MCP 客户端**（任选其一）：

- **Claude Code**：`claude mcp add --scope user --transport http burpshot http://127.0.0.1:17707/mcp`
  （项目根目录的 `.mcp.json` 也已配好，直接在该目录打开 Claude Code 即可）
- **ARTEX**：传输方式 `http`，URL `http://127.0.0.1:17707/mcp`（也支持 `sse` + `http://127.0.0.1:17707/sse`）
- **只支持 stdio 的客户端**：命令 `python3.9`，参数 `["<项目目录>/mcp_server/server.py"]`（只是薄转发，无逻辑）

**3. 直接跟 AI 说**，比如：

> 用 Burp 测一下 `http://target/search?q=1` 有没有 XSS：把 payload 发到 Repeater，截一张证明图。

## 工具一览（8 个）

| 工具 | 干什么 |
|---|---|
| `burp_status` | 连接状态、Burp 版本、窗口信息、当前工具页 |
| `burp_send_http` | 用 Burp 发一个 HTTP 请求（不切界面），返回状态码/头/体 |
| `burp_repeater_send` | 新建 Repeater 命名标签页 → 切过去 → 点「发送」→ 等响应出现 |
| `burp_editor_scroll` | 滚动请求/响应编辑器：`delta_lines`/`delta_pages`/`delta_pixels`/`top_line`/`percent`，或 `text` 关键词定位（`occurrence`/`next` 选第几处，`highlight` 高亮） |
| `burp_screenshot` | 截 Burp 界面：`window`（默认）/ `tool` / `repeater_tab` |
| `burp_browser_screenshot` | Burp 自带 Chromium 截图：`mode:"window"`（带地址栏）/ `mode:"page"`（无头纯页面） |
| `burp_ui` | 列出/切换工具页和 Repeater 标签页、`click` 点控件 |
| `burp_http_history` | 查 HTTP 历史（`list` / `get` / `select`） |

## 权限说明（就这一张表）

| 能力 | 需要什么 |
|---|---|
| `burp_screenshot`、`burp_editor_scroll`、发包、Repeater、历史 | 什么都不需要 |
| 浏览器 `mode:"page"`（无地址栏） | 什么都不需要（无头 Linux 也能用） |
| 浏览器 `mode:"window"`（带地址栏/弹窗的整窗） | macOS「屏幕录制」：系统设置 → 隐私与安全性 → 录屏与系统录音 → 勾选 **Burp Suite Professional** → 重启 Burp（BurpShot 标签页有「请求屏幕录制权限」按钮）。截图时浏览器窗口会在屏幕上出现 1–3 秒后自动关闭 |

## 常见问题

- **`burp_send_http` / Repeater 的请求不在 HTTP 历史里**：正常，Burp 只记录走代理的流量。要历史截图请让流量走 Burp 代理（浏览器或 `curl -x`）。
- **浏览器截图没有地址栏**：那是 `mode:"page"`（无头页面）。默认 `mode:"window"` 才有浏览器外框，需屏幕录制权限。
- **alert 弹窗截图页面区发黑**：Chrome 弹窗时会把页面置暗，弹窗显示在窗口上方居中、地址栏显示完整 payload——真实表现。
- **截图清晰度**：默认 2x（1512 宽的 Burp 窗 → 3024×1712），可用 `scale` / `max_width` 调；默认存到 `~/BurpShot/screenshots/`。
- **端口被占用**：自动顺延（实际端口看 `burp_status` 或 BurpShot 标签页），stdio 桥会从 `~/.burpshot/runtime.json` 自动读取。
- **平台**：macOS 为主（`mode:"window"` 仅 macOS）；Burp 界面截图/滚动/发包是纯 Java，Linux + Xvfb 可用；`mode:"page"` 在无头 Linux 可用。

## 开发 & 测试

```bash
./extension/build.sh                       # 编译扩展（需要 JDK 22+；首次自动下载 Montoya API）
python3.9 tests/local_target.py 18999 &    # 本地回显靶机
python3.9 tests/mcp_transport_test.py 17707   # MCP 协议层 27 项
python3.9 tests/browser_test.py 17707         # 浏览器截图 + 点击 15 项
python3.9 tests/editor_scroll_test.py 17707   # 编辑器滚动 34 项
./tests/run_smoke.sh                       # stdio 桥全链路冒烟
scripts/test_burp_instance.sh              # 起一个隔离的测试 Burp（独立 user.home/项目/代理 18080，改 jar 自动重载）
```

目录结构：

```
dist/burpshot-extension.jar   # 加载到 Burp 的插件（扩展 + MCP 服务 + 全部工具逻辑）
extension/src/burpshot/       # Java 源码（无第三方依赖）：BurpShotApi / McpHttpTransport / McpTools /
                              #   SwingOps / BurpBrowser / CdpWs / MacWindows / MiniHttpServer / BurpShotTab / Json
mcp_server/server.py          # 可选：只支持 stdio 的客户端用的薄桥（stdio ↔ http://127.0.0.1:17707/mcp）
tests/                        # 测试靶机 + 三套测试 + 冒烟脚本
scripts/test_burp_instance.sh # 开发用隔离测试实例
samples/                      # 示例截图
```

详细版本改动见 [CHANGELOG.md](CHANGELOG.md)。
