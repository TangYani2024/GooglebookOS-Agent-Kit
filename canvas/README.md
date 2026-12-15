# Agent Canvas (`org.gbos.canvas`)

面向 GooglebookOS 桌面的轻量级富媒体推送画布：
- **后端**：零第三方依赖 Node.js 服务，监听 `127.0.0.1:7688`，通过 SSE (`/api/events`) 实时向桌面端推送更新；
- **客户端**：极简原生 Android WebView APK（`org.gbos.canvas`），支持自由窗口缩放；窗口未开时自动弹窗，已并排打开时无感刷新**不抢键盘焦点**；
- **命令行**：`canvas-push`，支持图片、Markdown 思维导图、Mermaid 流程图、长篇 Markdown 文档、SVG 与交互式 HTML 卡片（如后台工作区实时监工页）。

## 常用推送命令

```bash
# 推图片（支持缩放、透明棋盘格、一键存相册）
canvas-push /tmp/result.png --title "运行结果" --note "后台快照"

# 推交互式思维导图（Markdown 标题或缩进列表）
canvas-push --type mindmap --title "系统架构" << 'EOF'
# GooglebookOS
## Ubuntu chroot
## Agent Pilot
EOF

# 推 Mermaid 架构图 / 流程图
canvas-push --type mermaid --title "调用链" << 'EOF'
flowchart LR
  Agent --> Pilot --> VirtualDisplay
EOF

# 推 Markdown 长报告或交互式 HTML 卡片
canvas-push /tmp/report.md --type markdown --title "分析报告"
canvas-push /tmp/monitor.html --type html --title "实时监控"

# 仅归档不弹窗 / 强制置顶
canvas-push /tmp/a.png --silent
canvas-push /tmp/a.png --focus
```
