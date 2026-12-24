# CozyTing Automation Helpers

本目录存放供 **Orca 原生三角色 Bot**（配合 Cloudflare Pages 边缘门卫 `POST /v1/github-webhook`）使用的确定性本地辅助脚本与 GitHub App 鉴权工具。所有敏感凭据、Webhook Secret、运行状态与冷却数据库均保存在仓库外部（默认 `~/.config/cozyting/`），绝不提交到 Git。

完整部署与 Bot 配置见 [`docs/agents/orca-setup.md`](../../docs/agents/orca-setup.md)。

## 文件说明

| 文件 | 作用 |
| --- | --- |
| `common.py` | 纯 Python 3 标准库公共模块：安全闸门路径裁决、Handoff 结构与路径穿越硬校验、SQLite 冷却库、GitHub App `gh` 封装、CI 等待、合并回写与兜底关单 |
| `orca-role-helper.py` | 供三个 Orca Bot 调用的确定性 CLI（`check-pr-gate` / `dispatch-handoff` / `pr-merged-writeback`） |
| `gh-app-token.sh` | 为 `triage` / `developer` / `reviewer` 三个 GitHub App 签发 1 小时 Installation Token（内置阻止 `developer` 直推 `main`） |
| `webhook.env.example` | 仓库外 `~/.config/cozyting/webhook.env` 环境变量模板 |

## 关键安全护栏（纯代码硬校验）

- **边缘验签与硬过滤**：由 Cloudflare Pages 门卫（`infra/cf/src/worker.js` `POST /v1/github-webhook`）校验 `X-Hub-Signature-256` HMAC、按 `X-GitHub-Delivery` 边缘去重、拦截 Bot/维护者普通评论、外部 fork PR 与非白名单 ChatOps，**不托管任何 GitHub App 私钥**；
- **受控自动派单**：`triage` 仅能写结构化 JSON 后调用 `orca-role-helper.py dispatch-handoff`，纯代码硬校验 Issue 编号一致、类别白名单（`bug` / `product_ux` / `compatibility_doc`，其中 `compatibility_doc` 强制 `scope_paths` 非空且仅限 `docs/COMPATIBILITY.md` 和/或 `docs/MIPLAY_SPEAKERS.md`）、禁区路径与目录穿越（`.github/`、`core/src/auth/`、`scripts/`、依赖/清单/凭据）、Open PR 防重与 SQLite 冷却窗口（默认 24 小时），通过后才读取本机受限 env 中的 `ORCA_DEVELOPER_WEBHOOK_URL` 转发；
- **确定性 PR 安全闸门**：`reviewer` 先调用 `orca-role-helper.py check-pr-gate --wait-ci`，改动触及 `.github/`、`core/src/auth/`、`android/app/src/main/java/com/cozyting/app/capture/`、`scripts/` 或依赖/权限/凭据文件时确定性标为 `safety_gate_needs_human: true`，禁止自动合并；
- **零私钥上云的合并回写**：`pr-merged-writeback` 直接使用本机 `cozyting-triage[bot]` 签发固定模板评论并兜底关闭关联 Issue，不经 AI 改写；
- **防命令注入**：所有子进程调用均为 `shell=False`，敏感 Webhook URL 与 Token 绝不通过命令行参数传入或打印到日志。
