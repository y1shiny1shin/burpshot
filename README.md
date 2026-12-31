# BurpShot

Burp Suite 的 MCP 插件：让 AI 真实操作 Burp——发包、发 Repeater、滚动长文本、截真实界面和浏览器窗口。Burp 里加载一个 jar 就能用，不用另起进程。

## 功能

- 用 Burp 的引擎发 HTTP 请求；或把请求发进 Repeater 的命名标签页，自动点「发送」并等响应出来
- 截 Burp 的真实界面：整个窗口、当前工具面板、或单个 Repeater 标签页——后台、被遮挡、最小化都能截
- 截 Burp 自带的 Chromium 浏览器：真实浏览器窗口（带标签栏和地址栏，alert 弹窗也截进整窗）；也可以只截无头页面。支持 POST 等方法、请求体、Cookie 和自定义请求头
- 长请求/响应可以滚动：滚多少由 AI 控制（行、页、像素、百分比），也可以按关键词滚过去并高亮，关键词有多处会列出全部位置
- 查询 HTTP 历史并选中某条再截图；切换 Burp 的工具页/标签页、点击界面控件
- Repeater 的「页面渲染」结果也能截
- 所有操作全局串行执行：并发调用自动排队，不会互相抢界面导致截错图

## 权限

只有**截浏览器整窗**需要授权：macOS 的「屏幕录制」——系统设置 → 隐私与安全性 → 录屏与系统录音 → 勾选 Burp Suite Professional → 重启 Burp。

其余功能（截 Burp 界面、滚动、发包、无头页面截图）**不需要任何权限**。

## 效果

| 浏览器整窗（带地址栏） | XSS 弹窗（整窗） |
|---|---|
| ![](samples/macos-browser-window.png) | ![](samples/macos-browser-alert.png) |
| 滚动到关键词并高亮 | Repeater「页面渲染」 |
| ![](samples/editor-scroll-highlight.png) | ![](samples/repeater-render-tab.png) |
| Repeater 整窗 | HTTP 历史选中条目 |
| ![](samples/repeater-window.png) | ![](samples/http-history.png) |

## 使用

1. Burp → 扩展 → 已安装 → 添加 → 类型选 Java → 选 `dist/burpshot-extension.jar`
2. MCP 客户端连 `http://127.0.0.1:17707/mcp`（Claude Code：`claude mcp add --transport http burpshot http://127.0.0.1:17707/mcp`；ARTEX 选 http 传输填同一地址；只支持 stdio 的客户端用 `mcp_server/server.py`）
3. 直接让 AI 去用

改动记录见 [CHANGELOG.md](CHANGELOG.md)。
