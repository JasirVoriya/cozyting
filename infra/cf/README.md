# CozyTing Cloudflare Edge（P0）

免费边缘入口：国内更易达的 **更新清单**、**APK 下载**，以及后续 **反馈网关**（P2）的落点。  
投送业务仍 100% 局域网；此处仅处理用户主动的分发 / 反馈出网。

## 组件

| 资源 | 名称 | 作用 |
| --- | --- | --- |
| Worker | `api` | `/v1/update.json` 改写下载链；`/v1/download/*` 从 R2 下发 |
| R2 | `cozyting-releases` | 存放 `android/<tag>/<apk>`；反馈包为 `feedback/<feedback_id>/…` 与 `feedback/by-issue/<n>.json`（建议对 `feedback/` 前缀设 **90 天**生命周期，不影响 `android/` APK） |
| Pages | `cozyting` | 镜像仓库 `docs/` 官网（由 `.github/workflows/pages.yml` 双发） |

## 已部署地址（本账号）

| 用途 | URL |
| --- | --- |
| Worker | https://api.cozyting.workers.dev |
| 更新清单 | https://api.cozyting.workers.dev/v1/update.json |
| 最新 APK | https://api.cozyting.workers.dev/v1/download/latest |
| Pages 镜像 | https://cozyting.pages.dev |
| 官网下载入口 | 中/英/日落地页主按钮均直链 `/v1/download/latest`（不再单独提供 `/download/` 落地页） |

> 若本机开了 Fake-IP / 透明代理导致 `*.workers.dev` TLS 失败，可用手机流量或关闭代理后再测。

## 路由

- `GET /health` — 存活检查
- `GET /v1/update.json` — 代理 GitHub 根目录 `update.json`，把 `download_url` 改写到本 Worker
- `GET /v1/download/latest` — stable 渠道最新 arm64 APK
- `GET /v1/download/:tag/:filename` — 指定版本；R2 未命中则 **302** 回 GitHub Releases
- `POST /v1/feedback` — App 内一键反馈（需 Secret `GITHUB_TOKEN`，Issues 写权限）。以 `feedback_id` 建一包：`feedback/<id>/meta.json` + 可选 `logs.txt` + 可选 `media/01.jpg|png|webp`（最多 3 张）；再代开 GitHub Issue。请求体硬顶约 3MB；日志约 1.5MB 字符；Issue 正文含 Feedback ID / 包链接，截图用 Markdown 内嵌，日志只放链接
- `GET /v1/feedback/:id` — 读取反馈包 `meta.json`（含 `issue_number` / `issue_html_url`，资源→Issue）
- `GET /v1/feedback/:id/logs` — 读取该包日志
- `GET /v1/feedback/:id/media/:name` — 读取该包媒体（`01.jpg` 等）
- `GET /v1/feedback/by-issue/:number` — 按 Issue 号反查反馈包 meta（Issue→资源）

### 反馈包布局（R2）

```text
feedback/<feedback_id>/
  meta.json
  logs.txt            # 可选
  media/01.jpg        # 可选，最多 3 张
feedback/by-issue/<issue_number>.json
```

### 反馈 Secret

```bash
cd infra/cf
# fine-grained PAT：仅目标仓 Issues: Read and write
echo -n "$GITHUB_FEEDBACK_PAT" | npx wrangler secret put GITHUB_TOKEN
```

## 本地部署

```bash
cd infra/cf
npm install
npx wrangler deploy
```

首次需本机已 `wrangler login`，且 Dashboard 已启用 R2、存在 bucket `cozyting-releases`。

### 手动灌入当前正式包到 R2

```bash
# 示例：v0.9.12
TAG=v0.9.12
FILE=cozyting-${TAG}-arm64-v8a.apk
curl -L -o "/tmp/${FILE}" \
  "https://github.com/JasirVoriya/cozyting/releases/download/${TAG}/${FILE}"
npx wrangler r2 object put "cozyting-releases/android/${TAG}/${FILE}" \
  --file="/tmp/${FILE}" --remote --content-type="application/vnd.android.package-archive"
```

## GitHub Actions Secrets（CI 双发 / 发版上传）

在仓库 Settings → Secrets 添加：

| Secret | 说明 |
| --- | --- |
| `CLOUDFLARE_ACCOUNT_ID`（**Actions Variable**） | `313a7c36e84108915074a628c89dfef4` |
| `CLOUDFLARE_API_TOKEN`（**Actions Secret**） | API Token：Workers Scripts Edit、Workers R2 Storage Edit、Account · Cloudflare Pages · Edit |

发版流水线在创建 GitHub Release 后，会把签名 APK 同步到 R2。  
Pages 流水线在部署 GitHub Pages 的同时，将同一 `_site` 推到 Cloudflare Pages 项目 `cozyting`。

## App 接入（P1）

将 `UpdateConfig.MANIFEST_PRIMARY_URL` 指到：

`https://api.cozyting.workers.dev/v1/update.json`

并保留现有 GitHub raw 为兜底。下载 URL 以清单为准（已改写），SHA-256 / 签名校验逻辑不变。
