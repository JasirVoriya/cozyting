# CozyTing Automation Helpers

本目录存放供 **Orca 原生三角色 Bot**（配合 Cloudflare Pages 边缘门卫 `POST /v1/github-webhook`）使用的确定性本地辅助脚本与 GitHub App 鉴权工具。所有敏感凭据、Webhook Secret、运行状态与冷却数据库均保存在仓库外部（默认 `~/.config/cozyting/`），绝不提交到 Git。

完整部署与 Bot 配置见 [`docs/agents/orca-setup.md`](../../docs/agents/orca-setup.md)。

## 文件说明

| 文件 | 作用 |
| --- | --- |
| `common.py` | 纯 Python 3 标准库公共模块：安全闸门路径裁决、Handoff 结构与路径穿越硬校验、SQLite 冷却库、GitHub App `gh` 封装、CI 等待、合并回写与兜底关单 |
| `orca-role-helper.py` | 供三个 Orca Bot 调用的确定性 CLI（`check-pr-gate` / `dispatch-handoff` / `pr-merged-writeback`） |
| `triage-sweep.py` | 纯标准库只读漏单巡检脚本：扫描近 N 天（默认 7 天）未获 `cozyting-triage[bot]` 评论的 Open Issue，带 6 小时仓库外 SQLite 冷却，供 Orca `--precheck` 零成本跳过空跑并补漏 |
| `gh-app-token.sh` | 为 `triage` / `developer` / `reviewer` 三个 GitHub App 签发 1 小时 Installation Token（内置阻止 `developer` 直推 `main`） |
| `webhook.env.example` | 仓库外 `~/.config/cozyting/webhook.env` 环境变量模板 |

## 漏单只读巡检（`triage-sweep.py`）

当实时 Webhook 对应的 Orca 自动化因配额上限（`dispatch_failed`）或瞬时故障丢单时，可用 `triage-sweep.py` 做低成本补漏：

- **纯只读查询**：经 `gh-app-token.sh triage --gh api ...`（`shell=False`）查询近 `--days` 天（默认 `7`）内新建的 Open Issue，排除 PR、本仓自有自动化 Bot 自建单（`cozyting-triage[bot]` / `cozyting-developer[bot]` / `cozyting-reviewer[bot]` / `cozyting-ops[bot]` / `github-actions[bot]` / `dependabot[bot]`；**保留** `cozyting-feedback[bot]` 代开的用户一键反馈单），以及已有 `cozyting-triage[bot]` 评论的单。
- **固定 JSON 输出与退出码**：stdout 始终输出 `{"missed":[{"number":...,"title":...,"created_at":...,"author":...}]}`。默认模式退出 `0`；传入 `--exit-if-empty` 时，有漏单退出 `0`、无漏单退出 `10`（API/鉴权失败退出 `1`），方便 Orca `--precheck` 在无漏单时以 `skipped_precheck` 直接跳过而不唤醒 Agent。
- **6 小时冷却库（仓库外）**：默认保存在 `~/.config/cozyting/webhook-router/state/triage_sweep.db`（权限 `0600`），同一 Issue 6 小时内不重复上报。配合 Orca `--precheck` 使用时，建议 `--precheck` 传 `--exit-if-empty --no-record-cooldown`（只读判断不提前消耗冷却），被唤醒后的 `cozyting-triage` 再执行不带 `--no-record-cooldown` 的 `triage-sweep.py` 拉取列表并写入冷却。
- **离线单测**：`python3 -m unittest discover -s scripts/webhook-router -p "test_*.py" -v`（不访问网络）。

## 关键安全护栏（纯代码硬校验）

- **边缘验签与硬过滤**：由 Cloudflare Pages 门卫（`infra/cf/src/worker.js` `POST /v1/github-webhook`）校验 `X-Hub-Signature-256` HMAC、按 `X-GitHub-Delivery` 边缘去重、拦截 Bot/维护者普通评论、外部 fork PR 与非白名单 ChatOps，**不托管任何 GitHub App 私钥**；
- **受控自动派单**：`triage` 仅能写结构化 JSON 后调用 `orca-role-helper.py dispatch-handoff`，纯代码硬校验 Issue 编号一致、类别白名单（`bug` / `product_ux` / `compatibility_doc`，其中 `compatibility_doc` 强制 `scope_paths` 非空且仅限 `docs/COMPATIBILITY.md` 和/或 `docs/MIPLAY_SPEAKERS.md`）、禁区路径与目录穿越（`.github/`、`core/src/auth/`、`scripts/`、依赖/清单/凭据）、Open PR 防重与 SQLite 冷却窗口（默认 24 小时），通过后才读取本机受限 env 中的 `ORCA_DEVELOPER_WEBHOOK_URL` 转发；
- **确定性 PR 安全闸门**：`reviewer` 先调用 `orca-role-helper.py check-pr-gate --wait-ci`，改动触及 `.github/`、`core/src/auth/`、`android/app/src/main/java/com/cozyting/app/capture/`、`scripts/` 或依赖/权限/凭据文件时确定性标为 `safety_gate_needs_human: true`，禁止自动合并；
- **零私钥上云的合并回写**：`pr-merged-writeback` 直接使用本机 `cozyting-triage[bot]` 签发固定模板评论并兜底关闭关联 Issue，不经 AI 改写；
- **防命令注入**：所有子进程调用均为 `shell=False`，敏感 Webhook URL 与 Token 绝不通过命令行参数传入或打印到日志。
