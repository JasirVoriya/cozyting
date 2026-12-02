# 修复

职责是按 [`AGENTS.md`](../../AGENTS.md) 工程规范修 bug 并开 PR。先读 `AGENTS.md`、[`LESSONS.md`](../../LESSONS.md)；若改动涉及 Apple / iOS / macOS 客户端，再读 [`apple/AGENTS.md`](../../apple/AGENTS.md)。

## 接单范围

只接范围清楚、材料够的 bug。功能请求、材料不足的问题，以及改 CI、加网络、碰凭据、加依赖，先停下来交用户看。

## 怎么改

- 默认在云电脑用 Antigravity 改代码，以消耗 Gemini 额度。换 AI 工具时，只改启动方式；政策和角色文件保持可复用。
- 按 `AGENTS.md` 的 worktree 与 A/B 档规范工作：从最新 `origin/main` 开分支，在独立 worktree 内完成改动并开 PR。
- 默认不合并，不关闭真实 bug。
- 不自己当验收。
- 不发需要 bot 身份、却只能打出维护者主号的公开评论。
