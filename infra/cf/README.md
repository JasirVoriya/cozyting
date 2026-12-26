# CozyTing Cloudflare Edge

免费边缘入口：国内更易达的 **产品官网**、**更新清单**、**APK 下载** 与 **反馈网关**，全部同源挂在 **Cloudflare Pages**。  
投送业务仍 100% 局域网；此处仅处理用户主动的分发 / 反馈出网。

## 组件

| 资源 | 名称 | 作用 |
| --- | --- | --- |
| Pages | `cozyting` | Advanced Mode：静态官网 + `_worker.js` API（`/health`、`/v1/*`） |
| R2 | `cozyting-releases` | 存放 `android/<tag>/<apk>` 与 `macos/<tag>/<dmg>`；反馈包为 `feedback/<feedback_id>/…` 与 `feedback/by-issue/<n>.json`（建议对 `feedback/` 前缀设 **90 天**生命周期，不影响安装包） |

> 历史独立 Worker `api`（`api.cozyting.workers.dev`）已废弃；**不再保留兼容跳转**。R2 仍通过 Pages Function binding `RELEASES` 读写，**不**暴露 `*.r2.dev` 公网域名。

## 已部署地址

| 用途 | URL |
| --- | --- |
| 产品官网 + API 同源 | https://cozyting.pages.dev |
| 存活检查 | https://cozyting.pages.dev/health |
| 更新清单 | https://cozyting.pages.dev/v1/update.json |
| 最新 APK | https://cozyting.pages.dev/v1/download/latest |
| 反馈提交 | `POST` https://cozyting.pages.dev/v1/feedback |
| 官网下载入口 | 中/英/日落地页主按钮均直链 `/v1/download/latest`（不再单独提供 `/download/` 落地页） |

## 路由

- `GET /health` — 存活检查
- `GET /v1/update.json` — 代理 GitHub 根目录 `update.json`，把 `download_url` 改写到本域
- `GET /v1/download/latest` — stable 渠道最新 arm64 APK
- `GET /v1/download/:tag/:filename` — 指定版本；R2 未命中则 **302** 回 GitHub Releases
- `POST /v1/feedback` — App 内一键反馈（优先 GitHub App Bot 鉴权，兼容旧 `GITHUB_TOKEN`，需目标仓 Issues 写权限）。以 `feedback_id` 建一包：`feedback/<id>/meta.json` + 可选 `logs.txt` + 可选 `media/01.jpg|png|webp`（最多 3 张）；再代开 GitHub Issue。请求体硬顶约 3MB；日志约 1.5MB 字符；Issue 正文只放附件包链接，截图用 Markdown 内嵌，日志只放链接
- `GET /v1/feedback/:id` — 读取反馈包 `meta.json`（含 `issue_number` / `issue_html_url`，资源→Issue）
- `GET /v1/feedback/:id/logs` — 读取该包日志
- `GET /v1/feedback/:id/media/:name` — 读取该包媒体（`01.jpg` 等）
- `GET /v1/feedback/by-issue/:number` — 按 Issue 号反查反馈包 meta（Issue→资源）
- `POST /v1/github-webhook` — GitHub Webhook 门卫（校验 `X-Hub-Signature-256` HMAC、按 `X-GitHub-Delivery` 边缘去重、硬过滤 Bot/维护者普通评论与外部 fork PR 及非白名单 ChatOps，按角色分流转发到 Orca 三个核心 Bot 及可选 `cozyting-ops` 运营 Bot 的私密 `webhook.call` URL；支持同一 PR 打开/合并事件同时扇出到 `reviewer`/`triage` 与 `ops`（含 `qq_dev_brief` S2/S3/S4 确定性快讯通道）；不托管任何 GitHub App 私钥）
- 其余路径 — `env.ASSETS.fetch` 静态官网

### 反馈包布局（R2）

```text
feedback/<feedback_id>/
  meta.json
  logs.txt            # 可选
  media/01.jpg        # 可选，最多 3 张
feedback/by-issue/<issue_number>.json
```

### 反馈 Secret（Pages）

推荐配置 **GitHub App**（以 `<app-name>[bot]` 身份提交 Issue，免主号绑定与 PAT 过期）：

1. 在 GitHub `Settings → Developer settings → GitHub Apps → New GitHub App` 创建 App：
   - 取消勾选 `Webhook → Active`
   - `Repository permissions → Issues` 设为 `Read and write`
   - `Where can this GitHub App be installed?` 选 `Only on this account`
2. 创建后记录 **App ID**，点击 **Generate a private key** 下载 `.pem` 私钥（Worker 原生兼容 GitHub 默认的 PKCS#1 与 PKCS#8，无需 `openssl` 转换）。
3. 在左侧 **Install App** 安装到目标单仓，从安装后页面 URL 末尾获取 **Installation ID**（`.../installations/<数字>`）。
4. 写入 Cloudflare Pages 项目 `cozyting` 的 Secrets：

```bash
cd infra/cf
echo -n "<APP_ID>" | npm run secret:app-id
echo -n "<INSTALLATION_ID>" | npm run secret:app-installation-id
cat /path/to/your-app.private-key.pem | npm run secret:app-private-key
```

> 兼容兜底：若上述三个 Secret 未配置齐全，Worker 会自动回退到旧 `GITHUB_TOKEN`（Fine-grained PAT，仅目标仓 `Issues: Read and write`）。确认 Bot 正常提交后，可在 Cloudflare Dashboard 删除旧 `GITHUB_TOKEN`。

```bash
cd infra/cf
# 仅在需要旧 PAT 兜底时配置
echo -n "$GITHUB_FEEDBACK_PAT" | npm run secret:feedback
```

### GitHub Webhook 门卫 Secrets（Pages）

用于 `POST /v1/github-webhook` 转发到 Orca 各角色 Bot 的专属 `webhook.call` URL（**不存放任何 `triage`/`developer`/`reviewer`/`ops` 私钥**）：

```bash
cd infra/cf
echo -n "<随机 HMAC Secret>" | npm run secret:webhook-secret
echo -n "<Orca triage webhook URL>" | npm run secret:orca-triage-url
echo -n "<Orca developer webhook URL>" | npm run secret:orca-developer-url
echo -n "<Orca reviewer webhook URL>" | npm run secret:orca-reviewer-url
# 可选：事件驱动 cozyting-ops（未配置时优雅跳过 ops 转发，不影响既有角色）
echo -n "<Orca ops webhook URL>" | npm run secret:orca-ops-url
```

> 可选环境变量（在 Pages Dashboard → Settings → Environment variables 配置）：
> - `CHATOPS_ALLOWED_USERS`：允许通过 `@cozyting-developer` / `@cozyting-reviewer` / `@cozyting-ops` 评论派单，或通过给 Issue/PR 打 `announce` / `roadmap` 标签触发 `ops_manual_trigger` 的 GitHub 登录名，逗号分隔（默认 `JasirVoriya`）。
> - `ENABLE_ISSUE_TRIAGE`：是否启用普通社区 Issue / 评论分诊（默认 `true`，设 `false` 可临时暂停）。
> - `ORCA_OPS_WEBHOOK_URL`（Secret，可选）：接收以下 `ops` 路由（未配置时优雅跳过，不影响 `triage`/`developer`/`reviewer`）：
>   - `release_published`：`release.published`（`subject_key = release:<tag_name>`），需在 GitHub Webhook 额外勾选 `release` 事件。
>   - `pr_merged_update`：带 `announce` 标签的同仓合并 PR（与 `triage/pr_merged_writeback` 自动扇出互不干扰）。
>   - `ops_manual_trigger`：白名单触发的 `@cozyting-ops` 评论、`issues.labeled` 加 `announce`/`roadmap`、已合并 PR 加 `announce` 或任意 PR 加 `roadmap`。
>   - `qq_dev_brief`：面向用户向里程碑的确定性 QQ 群研发简报通道（不推送 S1 原始新开 Issue，信封附 `brief_stage` 与 `event_key` 供下游 Exactly-Once 去重）：
>     - **S2（`brief_stage: "confirmed"`）**：`issues.labeled` 加 `confirmed`（仅限维护者白名单或 `cozyting-triage[bot]`，Open 非 PR，排除 `duplicate`/`invalid`/`wontfix`/`question`/`ci`/`chore`/`documentation`/`automation`/`dependencies`），`event_key = issue:<issue_number>:confirmed`。
>     - **S3（`brief_stage: "pr_opened"`）**：同仓非草稿、非 Dependabot 的 `pull_request.opened`（与 `reviewer/pr_auto_review` 并行扇出）或 `pull_request.ready_for_review`，排除噪声标签与 `ci`/`docs`/`chore`/`test`/`build`/`style`/`refactor` 标题前缀，要求关联 Issue（`Fixes/Closes/Resolves/Refs/Related to #N`）、用户向标签（`bug`/`compatibility`/`enhancement`/`announce`）或 `feat`/`fix` 标题前缀；`event_key = issue:<first_issue>:pr_opened`（无关联 Issue 时 `pr:<pr_number>:opened`）。
>     - **S4（`brief_stage: "pr_merged"`）**：同仓非 Dependabot 合并 PR（`pull_request.closed` 且 `merged === true`），除显式 `announce` 标签外同样排除噪声标签与非用户向标题前缀，要求具备用户向信号；`event_key = pr:<pr_number>:merged`（保留 `triage/pr_merged_writeback` 与 `announce` 的 `pr_merged_update` 扇出）。

## 本地组装与部署

```bash
cd infra/cf
npm install

# 组装最小站点 + Advanced Mode 入口（或直接依赖 CI 的 _site）
mkdir -p .pages-site
cp src/worker.js .pages-site/_worker.js
# 可选：同步 docs/ 静态站到 .pages-site/

npx wrangler pages deploy .pages-site --project-name=cozyting
```

首次需本机已 `wrangler login`，且 Dashboard 已启用 R2、存在 bucket `cozyting-releases`。  
`wrangler.toml` 为 Pages 项目绑定的真相源（R2 `RELEASES` + vars）。

### 手动灌入当前正式包到 R2

```bash
# 示例：v0.9.13
TAG=v0.9.13
FILE=cozyting-${TAG}-arm64-v8a.apk
curl -L -o "/tmp/${FILE}" \
  "https://github.com/JasirVoriya/cozyting/releases/download/${TAG}/${FILE}"
npx wrangler r2 object put "cozyting-releases/android/${TAG}/${FILE}" \
  --file="/tmp/${FILE}" --remote --content-type="application/vnd.android.package-archive"
```

### 停用旧独立 Worker `api`

确认 Pages 上 `/health`、`/v1/update.json`、`/v1/download/latest`、反馈读写均正常后：

```bash
npx wrangler delete api --force
```

## GitHub Actions Secrets（CI 双发 / 发版上传）

在仓库 Settings → Secrets 添加：

| Secret | 说明 |
| --- | --- |
| `CLOUDFLARE_ACCOUNT_ID`（**Actions Variable**） | Cloudflare Account ID |
| `CLOUDFLARE_API_TOKEN`（**Actions Secret**） | API Token：Account · Cloudflare Pages · Edit、Workers R2 Storage Edit |

发版流水线在创建 GitHub Release 后，会把签名 APK 同步到 R2。  
Pages 流水线在部署 GitHub Pages 的同时，将同一 `_site`（含 `_worker.js`）推到 Cloudflare Pages 项目 `cozyting`，并应用本目录 `wrangler.toml` 绑定。

## App 接入

将清单主源指到：

`https://cozyting.pages.dev/v1/update.json`

反馈：

`https://cozyting.pages.dev/v1/feedback`

并保留 GitHub raw / Releases API 为兜底。下载 URL 以清单为准（已改写到本域），SHA-256 / 签名校验逻辑不变。
