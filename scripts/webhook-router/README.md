# CozyTing Automation Helpers

本目录存放供 **Orca 原生三角色 Bot**（配合 Cloudflare Pages 边缘门卫 `POST /v1/github-webhook`）使用的确定性本地辅助脚本与 GitHub App 鉴权工具。所有敏感凭据、Webhook Secret、运行状态与冷却数据库均保存在仓库外部（默认 `~/.config/cozyting/`），绝不提交到 Git。

完整部署与 Bot 配置见 [`docs/agents/orca-setup.md`](../../docs/agents/orca-setup.md)。

## 文件说明

| 文件 | 作用 |
| --- | --- |
| `common.py` | 纯 Python 3 标准库公共模块：安全闸门路径裁决、Handoff 结构与路径穿越硬校验、SQLite 冷却库、GitHub App `gh` 封装、CI 等待、合并回写与兜底关单 |
| `orca-role-helper.py` | 供三个 Orca Bot 调用的确定性 CLI（`check-pr-gate` / `dispatch-handoff` / `pr-merged-writeback`） |
| `triage-sweep.py` | 纯标准库只读漏单巡检脚本：扫描近 N 天（默认 7 天）未获 `cozyting-triage[bot]` 评论的 Open Issue，带 6 小时仓库外 SQLite 冷却，供 Orca `--precheck` 零成本跳过空跑并补漏 |
| `automation-watchdog.py` | 纯标准库无模型依赖失败监控脚本：巡检一个或多个目标 Orca 自动化最近运行的 `dispatch_failed` / `failed` 记录，默认 `auto` 模式优先 `orca bot post --to owner` 并在未绑定外部 IM 时自动降级到原生 Orca 站内信（`orca orchestration send`），仅在投递成功后写入 `0600` 分自动化已告警账本 |
| `systemd/` | `cozyting-automation-watchdog.service` 与 `.timer`（每 15 分钟、`Persistent=true`）用户级 systemd 模板 |
| `gh-app-token.sh` | 为 `triage` / `developer` / `reviewer` 三个 GitHub App 签发 1 小时 Installation Token（内置阻止 `developer` 直推 `main`） |
| `webhook.env.example` | 仓库外 `~/.config/cozyting/webhook.env` 环境变量模板 |

## 漏单只读巡检（`triage-sweep.py`）

当实时 Webhook 对应的 Orca 自动化因配额上限（`dispatch_failed`）或瞬时故障丢单时，可用 `triage-sweep.py` 做低成本补漏：

- **纯只读查询**：经 `gh-app-token.sh triage --gh api ...`（`shell=False`）查询近 `--days` 天（默认 `7`）内新建的 Open Issue，排除 PR、本仓自有自动化 Bot 自建单（`cozyting-triage[bot]` / `cozyting-developer[bot]` / `cozyting-reviewer[bot]` / `cozyting-ops[bot]` / `github-actions[bot]` / `dependabot[bot]`；**保留** `cozyting-feedback[bot]` 代开的用户一键反馈单）、仓库所有者/维护者自建单（默认忽略 `GITHUB_REPO` 的 owner 登录名，不区分大小写，可通过环境变量 `TRIAGE_SWEEP_IGNORE_AUTHORS` 或 CLI 参数 `--ignore-author` 追加），以及已有 `cozyting-triage[bot]` 评论的单。
- **固定 JSON 输出与退出码**：stdout 始终输出 `{"missed":[{"number":...,"title":...,"created_at":...,"author":...}]}`。默认模式退出 `0`；传入 `--exit-if-empty` 时，有漏单退出 `0`、无漏单退出 `10`（API/鉴权失败退出 `1`），方便 Orca `--precheck` 在无漏单时以 `skipped_precheck` 直接跳过而不唤醒 Agent。
- **6 小时冷却库（仓库外）**：默认保存在 `~/.config/cozyting/webhook-router/state/triage_sweep.db`（权限 `0600`），同一 Issue 6 小时内不重复上报。配合 Orca `--precheck` 使用时，建议 `--precheck` 传 `--exit-if-empty --no-record-cooldown`（只读判断不提前消耗冷却），被唤醒后的 `cozyting-triage` 再执行不带 `--no-record-cooldown` 的 `triage-sweep.py` 拉取列表并写入冷却。
- **离线单测**：`python3 -m unittest discover -s scripts/webhook-router -p "test_*.py" -v`（不访问网络）。

## 无模型依赖的自动化失败监控（`automation-watchdog.py` + `systemd`）

为避免同模型配额耗尽时告警自动化本身也 `dispatch_failed`，`automation-watchdog.py` 完全不依赖任何 LLM，由本机用户级 `systemd` 定时驱动：

- **工作原理**：通过 `ORCA_CLI_COMMAND`（默认 `orca`）对一个或多个目标自动化（`ORCA_WATCHDOG_AUTOMATION_IDS` 逗号分隔，向后兼容单 ID `ORCA_WATCHDOG_AUTOMATION_ID` 或重复 `--automation-id`）执行 `automations runs --id <id> --limit 20 --json`（`shell=False`），筛选尚未记录在 `~/.config/cozyting/webhook-router/state/automation_watchdog_seen.json`（权限 `0600`，按自动化 ID 分桶并向后兼容旧版 `seen_ids`）中的 `dispatch_failed` / `failed` 运行。告警模式由 `--alert-mode` / `ORCA_WATCHDOG_ALERT_MODE` 控制（默认 `auto`）：优先经 `bot post --to owner --bot <bot> --text-file - --json` 投递；若返回未绑定飞书/Telegram/iMessage Owner DM 错误，则自动降级为原生 Orca 站内信 `orchestration send --to bot:<bot> --type status --from watchdog --subject <subject> --body-file - --json`（也可显式指定 `owner-dm` 或 `orca-mail`）。**仅在投递成功后**才原子写回已告警 run ID；多自动化中任一巡检或投递失败时仍继续巡检其余自动化并持久化已成功条目，但最终返回非零退出码（Fail-Closed）。
- **安装与启用步骤**：
  1. 在仓库外 `~/.config/cozyting/webhook.env`（权限 `600`）配置：
     ```bash
     REPO_DIR=/path/to/cozyting
     # 支持逗号分隔监控多条自动化（也向后兼容单条 ORCA_WATCHDOG_AUTOMATION_ID）
     ORCA_WATCHDOG_AUTOMATION_IDS=<Automation ID 1>,<Automation ID 2>
     ORCA_WATCHDOG_BOT=cozyting-bot
     # auto（默认：优先 owner DM，未绑定时自动降级到 Orca 站内信）| owner-dm | orca-mail
     ORCA_WATCHDOG_ALERT_MODE=auto
     ORCA_CLI_COMMAND=<稳定的已注册 orca shim 路径，如 orca 或 ~/.local/bin/orca>
     ```
     > 提示：Linux AppImage 版 Orca 每次重启都会更换 `/tmp/.mount_orca-*` 挂载路径，请优先配置稳定注册的 `orca` shim 路径而不要写死临时 `/tmp/.mount_orca-*` 路径；配套 `cozyting-automation-watchdog.service` 已移除 `PrivateTmp=true` 以确保 shim 可访问宿主机 `/tmp` 下的挂载点。
  2. 首次启用前，先将历史已知失败记录写入 seen 文件（不发重复告警）：
     ```bash
     python3 scripts/webhook-router/automation-watchdog.py --seed
     ```
  3. 复制用户级 unit 并启用定时器（每 15 分钟执行，`Persistent=true`）：
     ```bash
     mkdir -p ~/.config/systemd/user
     cp scripts/webhook-router/systemd/cozyting-automation-watchdog.service \
        scripts/webhook-router/systemd/cozyting-automation-watchdog.timer \
        ~/.config/systemd/user/
     systemctl --user daemon-reload
     systemctl --user enable --now cozyting-automation-watchdog.timer
     systemctl --user list-timers cozyting-automation-watchdog.timer
     ```

## 关键安全护栏（纯代码硬校验）

- **边缘验签与硬过滤**：由 Cloudflare Pages 门卫（`infra/cf/src/worker.js` `POST /v1/github-webhook`）校验 `X-Hub-Signature-256` HMAC、按 `X-GitHub-Delivery` 边缘去重、拦截 Bot/维护者普通评论、外部 fork PR 与非白名单 ChatOps，**不托管任何 GitHub App 私钥**；
- **受控自动派单**：`triage` 仅能写结构化 JSON 后调用 `orca-role-helper.py dispatch-handoff`，纯代码硬校验 Issue 编号一致、类别白名单（`bug` / `product_ux` / `compatibility_doc`，其中 `compatibility_doc` 强制 `scope_paths` 非空且仅限 `docs/COMPATIBILITY.md` 和/或 `docs/MIPLAY_SPEAKERS.md`）、禁区路径与目录穿越（`.github/`、`core/src/auth/`、`scripts/`、依赖/清单/凭据）、Open PR 防重与 SQLite 冷却窗口（默认 24 小时），通过后才读取本机受限 env 中的 `ORCA_DEVELOPER_WEBHOOK_URL` 转发；
- **确定性 PR 安全闸门**：`reviewer` 先调用 `orca-role-helper.py check-pr-gate --wait-ci`，改动触及 `.github/`、`core/src/auth/`、`android/app/src/main/java/com/cozyting/app/capture/`、`scripts/` 或依赖/权限/凭据文件时确定性标为 `safety_gate_needs_human: true`，禁止自动合并；
- **零私钥上云的合并回写**：`pr-merged-writeback` 直接使用本机 `cozyting-triage[bot]` 签发固定模板评论并兜底关闭关联 Issue，不经 AI 改写；
- **防命令注入**：所有子进程调用均为 `shell=False`，敏感 Webhook URL 与 Token 绝不通过命令行参数传入或打印到日志。
