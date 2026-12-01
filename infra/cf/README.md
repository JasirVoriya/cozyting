# CozyTing Cloudflare Edge

免费边缘入口：国内更易达的 **产品官网**、**更新清单**、**APK 下载** 与 **反馈网关**，全部同源挂在 **Cloudflare Pages**。  
投送业务仍 100% 局域网；此处仅处理用户主动的分发 / 反馈出网。

## 组件

| 资源 | 名称 | 作用 |
| --- | --- | --- |
| Pages | `cozyting` | Advanced Mode：静态官网 + `_worker.js` API（`/health`、`/v1/*`） |
| R2 | `cozyting-releases` | 存放 `android/<tag>/<apk>`；反馈包为 `feedback/<feedback_id>/…` 与 `feedback/by-issue/<n>.json`（建议对 `feedback/` 前缀设 **90 天**生命周期，不影响 `android/` APK） |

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
- `POST /v1/feedback` — App 内一键反馈（需 Secret `GITHUB_TOKEN`，Issues 写权限）。以 `feedback_id` 建一包：`feedback/<id>/meta.json` + 可选 `logs.txt` + 可选 `media/01.jpg|png|webp`（最多 3 张）；再代开 GitHub Issue。请求体硬顶约 3MB；日志约 1.5MB 字符；Issue 正文只放附件包链接，截图用 Markdown 内嵌，日志只放链接
- `GET /v1/feedback/:id` — 读取反馈包 `meta.json`（含 `issue_number` / `issue_html_url`，资源→Issue）
- `GET /v1/feedback/:id/logs` — 读取该包日志
- `GET /v1/feedback/:id/media/:name` — 读取该包媒体（`01.jpg` 等）
- `GET /v1/feedback/by-issue/:number` — 按 Issue 号反查反馈包 meta（Issue→资源）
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

```bash
cd infra/cf
# fine-grained PAT：仅目标仓 Issues: Read and write
# 从旧 Worker 迁过来时必须重新 put 到 Pages 项目（不会自动继承）
echo -n "$GITHUB_FEEDBACK_PAT" | npm run secret:feedback
```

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
