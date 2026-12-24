# CozyTing Event-Driven Webhook Router

本目录存放与具体 AI 工具和宿主机解耦的 GitHub Webhook 路由、角色执行适配器与本地自测脚本。所有敏感凭据、Webhook Secret、运行状态与日志均保存在仓库外部（默认 `~/.config/cozyting/`），绝不提交到 Git。

## 文件说明

| 文件 | 作用 |
| --- | --- |
| `server.py` | 纯 Python 3 标准库实现的 Webhook 接收与看门狗服务（默认监听 `127.0.0.1:18765`） |
| `orca-role-helper.py` | 供 Orca 原生三 Bot 调用的确定性本地辅助 CLI（复用 `server.py` 的 CI 等待、安全闸门、Handoff 硬校验与冷却、合并回写），见 [`docs/agents/orca-setup.md`](../../docs/agents/orca-setup.md) |
| `run-role.sh` | 解耦的角色执行器（默认调用 `agy --print`；可选配置 `APP_BRIDGE_SOCKET` 优先投递到桌面端 App Sidecar 会话并在 App 离线时自动回退 CLI） |
| `gh-app-token.sh` | 为 `triage` / `developer` / `reviewer` 三个 GitHub App 签发 1 小时 Installation Token |
| `smoke-test.sh` | 10 项本地 `--dry-run` 烟雾测试脚本 |
| `webhook.env.example` | 环境变量配置模板 |
| `cozyting-webhook-router.service.example` | Linux `systemd --user` 常驻服务模板 |

## 安全护栏（纯代码硬校验）

- 强制校验 `X-Hub-Signature-256` HMAC-SHA256 签名，失败返回 `401`；
- 基于 SQLite 按 `X-GitHub-Delivery` 持久化去重，按 Issue/PR 编号使用 `fcntl.flock` 防并发踩踏；
- ChatOps `@cozyting-developer` / `@cozyting-reviewer` 仅放行 `CHATOPS_ALLOWED_USERS` 白名单内的维护者；
- 开启 `ENABLE_ISSUE_TRIAGE=true` 后，非 ChatOps 的普通社区 Issue 评论会路由给 `triage`（用于已关旧单复发核实与日志补充），并强制拦截 Bot 账号及维护者普通回复以防自触发死循环；
- 开启 `ENABLE_AUTO_DEVELOPER_HANDOFF=true` 后，`triage` 仅能通过本次受控的本地 `handoff_output_path` 结构化 JSON 请求自动派单给 `developer`；Router 会用纯代码硬校验 Issue 编号一致、类别白名单（`bug` / `product_ux`）、开发前禁区路径（`.github/`、`core/src/auth/`、`scripts/`、依赖/清单/凭据）、Open PR 防重与 SQLite 冷却窗口（默认 24 小时），绝不通过公开评论文本自动触发开发；
- 仅处理本仓分支 PR，外部 fork PR 直接忽略；
- PR 改动触及 `.github/`、`core/src/auth/`、`android/app/src/main/java/com/cozyting/app/capture/`、`scripts/` 或依赖/权限/凭据文件时，确定性标为 `NEEDS_HUMAN` 禁止自动合并；
- Issue/PR 文本通过临时 JSON 文件路径传入，全程 `shell=False` 防命令注入。

## 快速部署（Linux）

```bash
# 1. 准备仓库外配置目录与权限
mkdir -p ~/.config/cozyting/github-apps ~/.config/cozyting/webhook-router
chmod 700 ~/.config/cozyting ~/.config/cozyting/github-apps ~/.config/cozyting/webhook-router

# 2. 复制并填写配置（生成随机 GITHUB_WEBHOOK_SECRET，权限 600）
cp scripts/webhook-router/webhook.env.example ~/.config/cozyting/webhook.env
chmod 600 ~/.config/cozyting/webhook.env

# 3. 安装 systemd --user 服务（替换 /path/to/cozyting 为实际仓库路径）
mkdir -p ~/.config/systemd/user
cp scripts/webhook-router/cozyting-webhook-router.service.example ~/.config/systemd/user/cozyting-webhook-router.service
systemctl --user daemon-reload
systemctl --user enable --now cozyting-webhook-router.service

# 4. 运行本地 10 项自测
scripts/webhook-router/smoke-test.sh --dry-run
```
