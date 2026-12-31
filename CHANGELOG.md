# 更新记录

## v0.6.0（2026-12-31）

- **所有操作全局串行执行**：新增全局公平锁（`BurpShotApi.OPS_LOCK`），所有 MCP 工具调用和 REST 操作接口一次只执行一个，并发请求自动排队；避免并行调用互相切换 Burp 当前工具页 / Repeater 标签页 / 编辑器滚动位置，导致截错图或返回别的标签页的响应（`/mcp`、`/sse` 长连接与 `/ping` 不占锁，`/sse` 仅 `/messages` 里的工具调用加锁）
  - `burp_status` 增加「串行执行」信息与历史最大并发数（`ops_max_concurrent`，串行下恒为 1）
- **`burp_browser_screenshot` 支持 POST 等方法、请求体、Cookie 和自定义请求头**
  - 新增 `method`（GET/POST/PUT/PATCH/DELETE/HEAD/OPTIONS，默认 GET）、`body`（字符串原样发送；对象/数组序列化为 JSON 并自动补 `Content-Type: application/json`）、`body_base64`、`cookies`（`"a=1; b=2"` 字符串、`{"a":"1"}` 对象或 `["a=1"]` 列表）
  - Cookie 通过 `Network.setCookie` 按目标 URL origin 写入浏览器 Cookie 存储；GET 自定义头走 `Network.setExtraHTTPHeaders`
  - 非 GET 导航：CDP 没有带 body 的导航接口，改为 `Fetch` 域名在 Request 阶段拦截文档请求，用 `Fetch.continueRequest` 改写为真实 method + postData(base64) + 合并后的请求头（原请求头 + 自定义头；Content-Length 被 Chrome 禁止手工设置，由 postData 自动计算）；`Page.navigate` 改为不等待响应发送，避免被暂停的请求卡住；window / page 两种模式共用同一套导航逻辑
  - GET/HEAD 带 body、不支持的 method 返回明确错误；结果文本新增「请求: POST | body N 字节 | cookies N 个（名称）| 自定义请求头 N 个（名称）」行
- 测试：`tests/browser_test.py` 新增 16 项 POST/Cookie/自定义头断言（`tests/local_target.py` 新增 `/last_post` 返回最近一次请求的 method/path/body/headers）；新增 `tests/concurrency_test.py`（9 项：并发 3 个 Repeater 发送 + status + ui + 截图，校验各自响应不串、历史最大并发为 1）；冒烟客户端选历史条目时跳过 favicon.ico（Burp 历史表格默认隐藏该行，不可选中）
- 回归（隔离测试实例）：transport 27/27、browser 31/31、editor_scroll 34/34、concurrency 9/9、stdio 冒烟通过

## v0.5.1（2026-12-31）

- `burp_editor_scroll` 关键词匹配返回的 `snippet` 改为**以匹配为中心**截取上下文（超长单行里不再只能看到行首）
- 修复 `lastMatchOffset`（`next:true` 的状态）强引用旧 `JTextArea` 的问题，改用 `WeakHashMap`
- 修正弹窗截图文案与工具描述：v0.4.6 起弹窗由 macOS 窗口服务器对主窗口屏幕区域**合成截取**（不再是"叠加弹窗窗口"）
- 测试与文档同步到 8 个工具：`tests/mcp_transport_test.py` 更新断言；冒烟客户端改为动态取 HTTP 历史 index（原先写死 `index:1`，遇到 Burp 表格默认不展示的 favicon 404 会误报）；README 精简重写
- 新增超长单行换行滚动/高亮的测试与示例图（`samples/editor-scroll-longline.png`）
- 回归：transport 27/27、browser 15/15、editor_scroll 34/34、stdio 冒烟通过

## v0.5.0（2026-12-31）

- 新增第 8 个工具 **`burp_editor_scroll`**：滚动 Repeater 当前标签页的请求/响应文本编辑器（美化/Raw 文本视图），纯进程内 Swing 操作（`JViewport` viewPosition + caret/selection），**不需要任何系统权限/屏幕控制权限**
  - Agent 控制滚动距离：`delta_lines`（正下负上）、`delta_pages`（可小数）、`delta_pixels`、绝对 `top_line` / `percent`
  - 关键词定位：`text`（可 `regex` / `case_sensitive`）、`align: top|center|bottom`、`highlight:true` 选中高亮；`line` / `offset` 定位
  - 多处匹配处理：返回 `共 N 处匹配` + 全部匹配列表（行/列/片段，最多 20 个）；默认第 1 处；`occurrence`（1 起，负数倒数）指定；`next:true` 依次跳下一处（到底后回到第 1 处并提示 `wrapped_to_first`）；越界/未找到明确报错
  - 返回滚动后视口顶/底行号、`scroll_y`/`scroll_x`/`max_scroll_y` 与匹配详情
- 新增 `tests/editor_scroll_test.py`（34 项）与 `tests/local_target.py` 的 `/long`（长响应）与 `/longline`（超长单行）端点
- 示例图：`samples/editor-scroll-highlight.png`、`samples/editor-scroll-longline.png`

## v0.4.6（2026-12-30）

- 修复 alert/confirm 弹窗整窗截图：Chrome 的 tab-modal 弹窗是独立透明窗口，其 backing store 只有主窗口缩小快照（backdrop），`screencapture -l<弹窗窗口>` 内容不可用（v0.4.5 的"等待动画稳定"无效）
  - 改为：弹窗出现时 `Page.bringToFront` → 等 700ms → 对主窗口所在屏幕矩形 `screencapture -x -R"x,y,w,h"` 由 macOS 窗口服务器合成截取（整窗 + 地址栏 + 居中弹窗同框），失败才回退旧方案
- 主 Burp（已授屏幕录制）实测通过：2560×1768，标签栏 + 含 payload 的完整 URL + `xss-proof` 弹窗；示例图 `samples/macos-browser-alert.png`

## v0.4.5（2026-12-30）

- 弹窗截图加入 900ms 等待 + 对话框窗口"连续两帧一致"稳定性循环（后证实问题非动画帧，见 v0.4.6 的真正修复）

## v0.4.4（2026-12-28）

- DevTools 启动行解析改为 token 可选：兼容原生 Chrome/Chromium（无 `with token` 的 `DevTools listening on ws://...`）；Burp 自带 Chromium 仍走 `x-burp-authorization`

## v0.4.3（2026-12-27）

- Linux 可移植性：Chromium 可执行文件探测支持多平台布局（macOS `Chromium.app/Contents/MacOS/Chromium`、Linux `chrome-linux/chrome` / `chrome-linux64/chrome` / `chrome` 等递归查找、Windows 候选），可用 `BURPSHOT_CHROMIUM` 覆盖；Linux 下自动追加 `--no-sandbox --disable-setuid-sandbox --disable-dev-shm-usage`；非 macOS 的 BurpShot 标签页文案修正
- 在无显示器的 Debian 12 服务器（Xvfb 跑 Burp + Chrome for Testing）实测：扩展加载、MCP 17707、Repeater 发送、`burp_screenshot`（3200×1800）、`mode:"page"` 2560×1600 经 Burp 代理入历史全部正常；`mode:"window"` 按预期报"仅支持 macOS"。Linux 上未做完整回归（`tests/browser_test.py` 需在目标机补跑）

## v0.4.2（2026-12-27）

- 清晰度默认值：`burp_screenshot` `max_width` 1800 → 3200（1512 宽窗口按原生 2x 输出 3024×1712，不再被压缩到 1.19x）；`burp_browser_screenshot` `device_scale_factor` 默认 2（page 模式 1280×800 → 2560×1600）、`max_width` 3200
- `burp_http_history select` 点击后等待 450ms 再返回，确保详情面板绘制完成后再截图
- 示例图：`samples/*` 各图按 2x 重新实拍

## v0.4.1（2026-12-27）

- 清晰度默认值调整（同 v0.4.2）

## v0.4.0（2026-12-27）

- `burp_browser_screenshot` 新增 `mode:"window"`（默认）：启动 Burp 自带 Chromium 可见窗口（走 Burp 代理）→ CDP 导航/等加载/监听弹窗 → `MacWindows`（`java.lang.foreign` 调 CoreGraphics，按 PID 枚举窗口 id/位置/是否在屏，无 JNI、无外部 helper）→ `screencapture -l<窗口id>` 截整窗（标签栏 + URL 地址栏 + 页面）；`mode:"page"` 保留为无头 CDP 页面截图
- 屏幕录制权限：BurpShot 标签页显示授权状态 + 「请求屏幕录制权限」按钮（`CGPreflightScreenCaptureAccess` / `CGRequestScreenCaptureAccess`）；未授权时返回带指引的报错，不静默降级
- `burp_ui` 新增 `click` action（按标签名/按钮文字/文本或 tooltip 关键字点击当前可见控件）；REST `POST /ui/click`
- 构建改为 `--release 22`（FFM 需要）；调试端点 `GET /debug/macwindows?pid=`

## v0.3.0（2026-12-27）

- 新增第 7 个工具 `burp_browser_screenshot`：用 Burp 自带 Chromium（burpbrowser）无头启动 + 走 Burp 代理 + CDP 截图（`mode:"page"`，当时尚无地址栏）
- 新增 `CdpWs.java`（手写最小 RFC 6455 WebSocket 客户端，带 `x-burp-authorization` 令牌头，解析 Burp 自带 Chromium 启动日志中的 token）
- `burp_ui` 增加 `click`；确认 Repeater「页面渲染」标签页是 Swing 渲染组件，`burp_screenshot` 可直接截到渲染结果

## v0.2.0（2026-12-27）

- MCP 协议层整体搬进扩展：默认监听 `127.0.0.1:17707`，直接提供
  - `POST /mcp`（MCP Streamable HTTP，2025-03-26 / 2025-06-18）
  - `GET /sse` + `POST /messages`（MCP legacy HTTP+SSE，2024-11-05）
  - 原有 REST 调试接口保留
- `mcp_server/server.py` 精简为约 150 行的 stdio ↔ HTTP 薄转发（无工具逻辑，仅 stdio-only 客户端需要）
- 工具定义/实现/截图存盘全部用 Java 在扩展内实现（`McpTools.java`、`McpHttpTransport.java`）；`MiniHttpServer` 增加 SSE 流式响应与更严格的 Host/Origin 校验（回环 Origin 放行 + CORS 预检）
- 客户端验证：Claude Code 以 HTTP 传输直连 `✔ Connected`；ARTEX 的 `mcphttp`（http / sse）与 `norma/mcp`（stdio）三种传输均实测通过

## v0.1.0（2026-12-27）

- 初版：Burp 扩展本地 HTTP 桥（默认 127.0.0.1:18765）+ Python MCP stdio 服务器（6 个工具）
  - `burp_status` / `burp_send_http` / `burp_repeater_send`（新建命名标签页、真实点击「发送」、轮询响应文本）/ `burp_screenshot`（Swing `printAll` 离屏渲染整窗/工具面板/Repeater 标签）/ `burp_ui` / `burp_http_history`（list / get / select 并模拟点击选中行）
- 解决 Burp 2026 中文界面的「发送」自绘按钮（JPanel+JLabel，非 JButton）：派发真实鼠标按下/释放/点击事件
- 支持 POST JSON / 表单 / 二进制体（`body_base64`）、按中英文标签别名匹配工具页与标签页
