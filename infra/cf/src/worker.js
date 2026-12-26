/**
 * CozyTing edge — Cloudflare Pages Advanced Mode (`_worker.js`)
 *
 * 部署在 cozyting.pages.dev：官网静态资源走 env.ASSETS，API 同源提供。
 *
 * GET  /health
 * GET  /v1/update.json                    代理并改写 download_url → 本域下载入口
 * GET  /v1/download/latest                按 stable 渠道最新 arm64 APK 从 R2 下发（缺则回源 GitHub 302）
 * GET  /v1/download/:tag/:name            按 R2 键 android/:tag/:name（APK）或 macos/:tag/:name（DMG）下发（缺则回源 GitHub 302）
 * POST /v1/feedback                       用户主动反馈 → 建反馈包 + 代开 GitHub Issue（优先 GitHub App Bot，兼容 GITHUB_TOKEN）
 * GET  /v1/feedback/:id                   读取反馈包 meta.json（含 issue 回指）
 * GET  /v1/feedback/:id/logs              读取反馈包 logs.txt
 * GET  /v1/feedback/:id/media/:name       读取反馈包截图等媒体
 * GET  /v1/feedback/by-issue/:number      按 Issue 号反查反馈包
 * POST /v1/github-webhook                 GitHub Webhook 门卫（HMAC 验签 / 去重 / 硬过滤 / 分流转发到 Orca Bot）
 *
 * 其余路径 → env.ASSETS.fetch（产品官网）。
 * 投送业务仍纯局域网；此处仅服务「用户主动的更新检查 / 安装包下载 / 反馈」、GitHub Webhook 转发与静态站。
 */

const GITHUB_DOWNLOAD_RE =
  /https:\/\/github\.com\/JasirVoriya\/cozyting\/releases\/download\/([^/"\s]+)\/([^/"\s]+)/g;

// 一反馈一包：日志接近本机轮转全量；可选少量截图；硬顶防异常撑爆
const MAX_FEEDBACK_BODY_BYTES = 3 * 1024 * 1024;
const MAX_FEEDBACK_DESC = 4000;
const MAX_FEEDBACK_LOGS = 1_500_000;
const MAX_FEEDBACK_MEDIA_ITEMS = 3;
const MAX_FEEDBACK_MEDIA_BYTES = 450 * 1024;
const MAX_FEEDBACK_MEDIA_TOTAL_BYTES = 1_200_000;
const FEEDBACK_CATEGORIES = new Set(["bug", "compatibility", "feature", "other"]);
const FEEDBACK_ID_RE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const FEEDBACK_MEDIA_NAME_RE = /^(0[1-3])\.(jpe?g|png|webp)$/i;
const FEEDBACK_MEDIA_TYPES = new Map([
  ["image/jpeg", "jpg"],
  ["image/jpg", "jpg"],
  ["image/png", "png"],
  ["image/webp", "webp"],
]);
const R2_FEEDBACK_PREFIX = "feedback";
const MAX_WEBHOOK_BODY_BYTES = 5 * 1024 * 1024;
const WEBHOOK_DEDUPE_TTL_SECONDS = 86400;
const DEV_MENTION_RE =
  /(?:^|[\s(（\[【>])@cozyting-developer(?=$|[\s.,!?;:：，。！？)）\]】])/;
const REV_MENTION_RE =
  /(?:^|[\s(（\[【>])@cozyting-reviewer(?=$|[\s.,!?;:：，。！？)）\]】])/;
const OPS_MENTION_RE =
  /(?:^|[\s(（\[【>])@cozyting-ops(?=$|[\s.,!?;:：，。！？)）\]】])/;
const REFS_ISSUE_RE =
  /\b(?:fix(?:es|ed)?|clos(?:e|es|ed)|resolv(?:e|es|ed)|refs?)(?::[ \t]*|[ \t]+)#(\d+)\b/gi;
const RELATED_ISSUE_RE = /\brelated(?:[ \t]+to)?(?::[ \t]*|[ \t]+)#(\d+)\b/gi;
const OPS_EXPLICIT_LABELS = new Set(["announce", "roadmap"]);
const OPS_MERGE_ANNOUNCE_LABEL = "announce";
const BRIEF_CONFIRMED_LABEL = "confirmed";
const BRIEF_CONFIRMED_TRUSTED_BOTS = new Set(["cozyting-triage[bot]"]);
const BRIEF_ISSUE_NOISE_LABELS = new Set([
  "duplicate",
  "invalid",
  "wontfix",
  "question",
  "ci",
  "chore",
  "documentation",
  "automation",
  "dependencies",
]);
const BRIEF_PR_NOISE_LABELS = new Set([
  "ci",
  "chore",
  "documentation",
  "automation",
  "dependencies",
]);
const BRIEF_USER_FACING_LABELS = new Set([
  "bug",
  "compatibility",
  "enhancement",
  "announce",
]);
const BRIEF_NON_USER_TITLE_RE =
  /^(ci|docs|chore|test|build|style|refactor)(\([^)]+\))?!?:/i;
const BRIEF_USER_TITLE_RE = /^(feat|fix)(\([^)]+\))?!?:/i;

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      return cors(new Response(null, { status: 204 }));
    }

    try {
      if (url.pathname === "/health") {
        return cors(
          json({
            ok: true,
            service: "cozyting-edge",
            host: "pages",
            routes: [
              "GET /v1/update.json",
              "GET /v1/download/latest",
              "GET /v1/download/:tag/:filename",
              "POST /v1/feedback",
              "GET /v1/feedback/:id",
              "GET /v1/feedback/:id/logs",
              "GET /v1/feedback/:id/media/:name",
              "GET /v1/feedback/by-issue/:number",
              "POST /v1/github-webhook",
            ],
          }),
        );
      }

      if (url.pathname === "/v1/github-webhook") {
        if (request.method !== "POST") {
          return methodNotAllowed("POST");
        }
        return await handleGitHubWebhook(request, env);
      }

      if (url.pathname === "/v1/feedback") {
        if (request.method !== "POST") {
          return cors(methodNotAllowed("POST, OPTIONS"));
        }
        return cors(await handleFeedback(request, env, url.origin));
      }

      const feedbackByIssue = url.pathname.match(
        /^\/v1\/feedback\/by-issue\/(\d+)$/,
      );
      if (feedbackByIssue) {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD, OPTIONS"));
        }
        return cors(
          await handleFeedbackByIssueGet(request, env, feedbackByIssue[1]),
        );
      }

      const feedbackMedia = url.pathname.match(
        /^\/v1\/feedback\/([^/]+)\/media\/([^/]+)$/,
      );
      if (feedbackMedia) {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD, OPTIONS"));
        }
        return cors(
          await handleFeedbackMediaGet(
            request,
            env,
            feedbackMedia[1],
            feedbackMedia[2],
          ),
        );
      }

      const feedbackLogs = url.pathname.match(/^\/v1\/feedback\/([^/]+)\/logs$/);
      if (feedbackLogs) {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD, OPTIONS"));
        }
        return cors(await handleFeedbackLogsGet(request, env, feedbackLogs[1]));
      }

      const feedbackMeta = url.pathname.match(/^\/v1\/feedback\/([^/]+)$/);
      if (feedbackMeta) {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD, OPTIONS"));
        }
        return cors(await handleFeedbackMetaGet(request, env, feedbackMeta[1]));
      }

      if (url.pathname === "/v1/update.json") {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD"));
        }
        return cors(await handleUpdateJson(request, env, ctx, url.origin));
      }

      if (url.pathname === "/v1/download/latest") {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD"));
        }
        return cors(await handleDownloadLatest(request, env, ctx));
      }

      const dl = url.pathname.match(/^\/v1\/download\/([^/]+)\/([^/]+)$/);
      if (dl) {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD"));
        }
        const tag = decodeURIComponent(dl[1]);
        const name = decodeURIComponent(dl[2]);
        return cors(await handleDownloadTagged(request, env, tag, name));
      }

      // 未知 /v1/* 仍返回 JSON 404；其余路径交给 Pages 静态资源。
      if (url.pathname === "/v1" || url.pathname.startsWith("/v1/")) {
        return cors(json({ error: "not_found" }, 404));
      }

      if (!env.ASSETS || typeof env.ASSETS.fetch !== "function") {
        return cors(
          json(
            {
              error: "assets_binding_missing",
              message: "Pages ASSETS binding is required",
            },
            500,
          ),
        );
      }
      return env.ASSETS.fetch(request);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      return cors(json({ error: "internal_error", message }, 500));
    }
  },
};

async function handleUpdateJson(request, env, ctx, origin) {
  const upstream = env.UPSTREAM_UPDATE_JSON;
  const cache = caches.default;
  const cacheKey = new Request(origin + "/v1/update.json#rewritten", {
    method: "GET",
  });

  if (request.method === "GET") {
    const hit = await cache.match(cacheKey);
    if (hit) {
      const cached = new Response(hit.body, hit);
      cached.headers.set("X-CozyTing-Cache", "HIT");
      return cached;
    }
  }

  const upstreamRes = await fetch(upstream, {
    method: "GET",
    headers: {
      "User-Agent": "CozyTing-Edge/1.0",
      Accept: "application/json",
      // 透传条件请求，便于 304
      "If-None-Match": request.headers.get("If-None-Match") || "",
      "If-Modified-Since": request.headers.get("If-Modified-Since") || "",
    },
    cf: { cacheTtl: 120, cacheEverything: true },
  });

  if (upstreamRes.status === 304) {
    return new Response(null, {
      status: 304,
      headers: {
        ETag: upstreamRes.headers.get("ETag") || "",
        "Cache-Control": "public, max-age=60",
        "X-CozyTing-Cache": "UPSTREAM-304",
      },
    });
  }

  if (!upstreamRes.ok) {
    return json(
      {
        error: "upstream_failed",
        status: upstreamRes.status,
      },
      502,
    );
  }

  const text = await upstreamRes.text();
  const rewritten = text.replace(
    GITHUB_DOWNLOAD_RE,
    (_, tag, name) => `${origin}/v1/download/${tag}/${name}`,
  );

  const headers = new Headers({
    "Content-Type": "application/json; charset=utf-8",
    "Cache-Control": "public, max-age=60, s-maxage=300",
    "X-CozyTing-Cache": "MISS",
    "X-Content-Type-Options": "nosniff",
  });
  const etag = upstreamRes.headers.get("ETag");
  if (etag) headers.set("ETag", etag);
  const lastMod = upstreamRes.headers.get("Last-Modified");
  if (lastMod) headers.set("Last-Modified", lastMod);

  const response = new Response(request.method === "HEAD" ? null : rewritten, {
    status: 200,
    headers,
  });

  if (request.method === "GET") {
    ctx.waitUntil(cache.put(cacheKey, response.clone()));
  }
  return response;
}

async function handleDownloadLatest(request, env, ctx) {
  // 先读改写后的清单，取 stable.android.assets[0]
  const origin = new URL(request.url).origin;
  const manifestRes = await handleUpdateJson(
    new Request(origin + "/v1/update.json", { method: "GET" }),
    env,
    ctx,
    origin,
  );
  if (!manifestRes.ok) {
    return json({ error: "manifest_unavailable" }, 502);
  }
  const manifest = await manifestRes.json();
  const asset = manifest?.channels?.stable?.android?.assets?.[0];
  const tag = manifest?.channels?.stable?.tag;
  if (!asset?.name || !tag) {
    return json({ error: "no_stable_android_asset" }, 404);
  }
  return handleDownloadTagged(request, env, tag, asset.name);
}

export function resolveReleaseStorage(env, tag, name) {
  const isDmg = String(name || "").toLowerCase().endsWith(".dmg");
  const prefix = isDmg
    ? (env.R2_MACOS_PREFIX || "macos").replace(/\/+$/, "")
    : (env.R2_ANDROID_PREFIX || "android").replace(/\/+$/, "");
  return {
    key: `${prefix}/${tag}/${name}`,
    defaultContentType: isDmg
      ? "application/x-apple-diskimage"
      : "application/vnd.android.package-archive",
  };
}

export async function handleDownloadTagged(request, env, tag, name) {
  if (!isSafePathSegment(tag) || !isSafePathSegment(name)) {
    return json({ error: "invalid_path" }, 400);
  }

  const { key, defaultContentType } = resolveReleaseStorage(env, tag, name);
  const object = await env.RELEASES.get(key);

  if (object) {
    const headers = new Headers();
    object.writeHttpMetadata(headers);
    headers.set("etag", object.httpEtag);
    headers.set(
      "Content-Type",
      object.httpMetadata?.contentType || defaultContentType,
    );
    headers.set(
      "Content-Disposition",
      `attachment; filename="${name.replace(/"/g, "")}"`,
    );
    headers.set("Cache-Control", "public, max-age=3600, immutable");
    headers.set("X-CozyTing-Source", "r2");
    if (request.method === "HEAD") {
      return new Response(null, { status: 200, headers });
    }
    return new Response(object.body, { status: 200, headers });
  }

  // R2 未命中：回源 GitHub Releases（海外仍可用；国内可能慢）
  const githubUrl = `https://github.com/JasirVoriya/cozyting/releases/download/${encodeURIComponent(tag)}/${encodeURIComponent(name)}`;
  const headers = new Headers({
    Location: githubUrl,
    "Cache-Control": "public, max-age=60",
    "X-CozyTing-Source": "github-fallback",
  });
  return new Response(null, { status: 302, headers });
}

function isSafePathSegment(value) {
  // 拒绝路径穿越与怪异字符；允许版本号与 APK 文件名常见字符
  return (
    typeof value === "string" &&
    value.length > 0 &&
    value.length < 200 &&
    !value.includes("..") &&
    /^[A-Za-z0-9._+-]+$/.test(value)
  );
}

async function handleFeedback(request, env, origin) {
  if (!hasGitHubFeedbackAuth(env)) {
    return json({ error: "feedback_not_configured" }, 503);
  }
  if (!env.RELEASES) {
    return json({ error: "feedback_storage_unavailable" }, 503);
  }

  const len = Number(request.headers.get("content-length") || "0");
  if (len > MAX_FEEDBACK_BODY_BYTES) {
    return json({ error: "payload_too_large" }, 413);
  }

  const ip =
    request.headers.get("cf-connecting-ip") ||
    request.headers.get("x-forwarded-for") ||
    "unknown";
  const rateKey = `feedback-rate:${ip}`;
  const rateHit = await caches.default.match(
    new Request("https://rate.local/" + rateKey),
  );
  if (rateHit) {
    return json({ error: "rate_limited" }, 429);
  }

  let raw;
  try {
    raw = await request.arrayBuffer();
  } catch {
    return json({ error: "invalid_body" }, 400);
  }
  if (raw.byteLength > MAX_FEEDBACK_BODY_BYTES) {
    return json({ error: "payload_too_large" }, 413);
  }

  let data;
  try {
    data = JSON.parse(new TextDecoder().decode(raw));
  } catch {
    return json({ error: "invalid_json" }, 400);
  }

  const category = String(data.category || "").trim();
  const description = String(data.description || "").trim();
  if (!FEEDBACK_CATEGORIES.has(category)) {
    return json({ error: "invalid_category" }, 400);
  }
  if (description.length < 8 || description.length > MAX_FEEDBACK_DESC) {
    return json({ error: "invalid_description" }, 400);
  }

  const appVersion = sanitizeLine(data.app_version, 80);
  const appVersionCode = Number(data.app_version_code);
  const deviceName = sanitizeLine(data.device_name || data.device_model, 120);
  const marketName = sanitizeLine(data.market_name, 120);
  const brand = sanitizeLine(data.brand, 60);
  const manufacturer = sanitizeLine(data.manufacturer, 60);
  const modelCode = sanitizeLine(data.model || data.device_model, 80);
  const oemRom = sanitizeLine(data.oem_rom, 160);
  const buildDisplay = sanitizeLine(data.build_display, 160);
  const platform = sanitizeLine(data.platform, 40) || "android";
  const androidRelease = sanitizeLine(data.android_release, 40);
  const androidSdk = Number(data.android_sdk);
  const logs =
    typeof data.logs === "string" ? data.logs.slice(0, MAX_FEEDBACK_LOGS) : "";

  const mediaParsed = parseFeedbackMedia(data.media);
  if (!mediaParsed.ok) {
    return json({ error: mediaParsed.error }, 400);
  }
  const mediaItems = mediaParsed.items;

  const ghAuth = await resolveGitHubAuthToken(env);
  if (!ghAuth.ok) {
    return json(
      {
        error: ghAuth.error,
        ...(ghAuth.status ? { status: ghAuth.status } : {}),
        ...(ghAuth.detail ? { detail: ghAuth.detail } : {}),
      },
      ghAuth.error === "feedback_not_configured" ? 503 : 502,
    );
  }

  const feedbackId = crypto.randomUUID();
  const packBase = `${R2_FEEDBACK_PREFIX}/${feedbackId}`;
  const packUrl = `${origin}/v1/feedback/${feedbackId}`;
  const commonMeta = {
    feedback_id: feedbackId,
    category,
    platform,
    app_version: appVersion,
    device_name: deviceName,
    stored_at: new Date().toISOString(),
  };

  let logsChars = 0;
  let logsUrl = null;
  if (logs) {
    const stored = await putFeedbackObject(
      env,
      `${packBase}/logs.txt`,
      logs,
      {
        contentType: "text/plain; charset=utf-8",
        contentDisposition: `inline; filename="cozyting-feedback-${feedbackId}-logs.txt"`,
      },
      commonMeta,
    );
    if (!stored.ok) {
      return json(
        { error: "feedback_store_failed", detail: stored.detail },
        502,
      );
    }
    logsChars = logs.length;
    logsUrl = `${packUrl}/logs`;
  }

  const mediaEntries = [];
  for (let i = 0; i < mediaItems.length; i += 1) {
    const item = mediaItems[i];
    const name = `${String(i + 1).padStart(2, "0")}.${item.ext}`;
    const stored = await putFeedbackObject(
      env,
      `${packBase}/media/${name}`,
      item.bytes,
      {
        contentType: item.contentType,
        contentDisposition: `inline; filename="cozyting-feedback-${feedbackId}-${name}"`,
      },
      {
        ...commonMeta,
        media_name: name,
      },
    );
    if (!stored.ok) {
      return json(
        { error: "feedback_store_failed", detail: stored.detail },
        502,
      );
    }
    mediaEntries.push({
      name,
      content_type: item.contentType,
      bytes: item.bytes.byteLength,
      url: `${packUrl}/media/${name}`,
    });
  }

  const titleDevice = deviceName || modelCode || "unknown";
  const title = `[反馈/${category}] ${titleDevice} · ${description.slice(0, 48)}`;
  const mediaMarkdown =
    mediaEntries.length > 0
      ? [
          "### 附带截图",
          "",
          ...mediaEntries.map(
            (m) => `![${m.name}](${m.url})`,
          ),
          "",
          ...mediaEntries.map((m) => `- \`${m.name}\`: ${m.url}`),
          "",
        ].join("\n")
      : "";

  const body = [
    "## 用户反馈（App 内一键上报）",
    "",
    `- **附件包**: ${packUrl}`,
    `- **类型**: \`${category}\``,
    `- **平台**: ${platform}`,
    `- **App 版本**: ${appVersion || "n/a"}${
      Number.isFinite(appVersionCode) && appVersionCode > 0
        ? ` (${appVersionCode})`
        : ""
    }`,
    `- **设备商品名**: ${deviceName || "n/a"}`,
    marketName ? `- **market_name**: ${marketName}` : null,
    `- **品牌 / 型号**: ${
      [brand || manufacturer, modelCode].filter(Boolean).join(" · ") || "n/a"
    }`,
    `- **OEM ROM**: ${oemRom || "n/a"}`,
    `- **Android**: ${androidRelease || "n/a"} (SDK ${
      Number.isFinite(androidSdk) ? androidSdk : "n/a"
    })`,
    buildDisplay ? `- **Build.DISPLAY**: ${buildDisplay}` : null,
    "",
    "### 问题描述",
    "",
    description,
    "",
    logsUrl
      ? [
          "### 附带日志",
          "",
          `- 完整日志已存本反馈包（约 ${logsChars} 字符），**不内嵌正文**以免 Issue 过长。`,
          `- 查看：${logsUrl}`,
          "",
        ].join("\n")
      : "_未附带日志_",
    "",
    mediaMarkdown || null,
    "> 本 Issue 由 Cloudflare Worker 代开；用户无 GitHub 账号亦可提交。反馈包路径含随机 UUID，请勿公开传播。",
  ]
    .filter((line) => line !== null)
    .join("\n");

  const repo = env.GITHUB_REPO || "JasirVoriya/cozyting";
  const ghRes = await fetch(`https://api.github.com/repos/${repo}/issues`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${ghAuth.token}`,
      Accept: "application/vnd.github+json",
      "User-Agent": "CozyTing-Edge-Feedback",
      "X-GitHub-Api-Version": "2022-11-28",
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      title,
      body,
      labels: buildFeedbackLabels(category),
    }),
  });

  const ghText = await ghRes.text();
  if (!ghRes.ok) {
    return json(
      {
        error: "github_create_failed",
        status: ghRes.status,
        detail: ghText.slice(0, 300),
        feedback_id: feedbackId,
        pack_url: packUrl,
      },
      502,
    );
  }

  let issue;
  try {
    issue = JSON.parse(ghText);
  } catch {
    return json(
      {
        error: "github_bad_response",
        feedback_id: feedbackId,
        pack_url: packUrl,
      },
      502,
    );
  }

  const issueNumber = Number(issue.number);
  const issueHtmlUrl = String(issue.html_url || "");
  const meta = {
    feedback_id: feedbackId,
    created_at: commonMeta.stored_at,
    category,
    platform,
    app_version: appVersion,
    app_version_code: Number.isFinite(appVersionCode) ? appVersionCode : null,
    device_name: deviceName,
    market_name: marketName || null,
    brand: brand || null,
    manufacturer: manufacturer || null,
    model: modelCode || null,
    oem_rom: oemRom || null,
    build_display: buildDisplay || null,
    android_release: androidRelease || null,
    android_sdk: Number.isFinite(androidSdk) ? androidSdk : null,
    issue_number: Number.isFinite(issueNumber) ? issueNumber : null,
    issue_html_url: issueHtmlUrl || null,
    has_logs: Boolean(logsUrl),
    logs_url: logsUrl,
    media: mediaEntries,
    pack_url: packUrl,
  };

  const metaStored = await putFeedbackObject(
    env,
    `${packBase}/meta.json`,
    JSON.stringify(meta, null, 2),
    {
      contentType: "application/json; charset=utf-8",
      contentDisposition: `inline; filename="cozyting-feedback-${feedbackId}-meta.json"`,
    },
    {
      ...commonMeta,
      issue_number: String(issueNumber || ""),
    },
  );
  if (!metaStored.ok) {
    return json(
      {
        error: "feedback_meta_store_failed",
        detail: metaStored.detail,
        feedback_id: feedbackId,
        pack_url: packUrl,
        number: issueNumber || null,
        html_url: issueHtmlUrl || null,
      },
      502,
    );
  }

  if (Number.isFinite(issueNumber) && issueNumber > 0) {
    await putFeedbackObject(
      env,
      `${R2_FEEDBACK_PREFIX}/by-issue/${issueNumber}.json`,
      JSON.stringify(
        {
          feedback_id: feedbackId,
          issue_number: issueNumber,
          issue_html_url: issueHtmlUrl || null,
          pack_url: packUrl,
          meta_url: packUrl,
        },
        null,
        2,
      ),
      {
        contentType: "application/json; charset=utf-8",
        contentDisposition: `inline; filename="cozyting-feedback-issue-${issueNumber}.json"`,
      },
      {
        feedback_id: feedbackId,
        issue_number: String(issueNumber),
        stored_at: commonMeta.stored_at,
      },
    );
  }

  // 每 IP 约 60s 一条，防刷
  await caches.default.put(
    new Request("https://rate.local/" + rateKey),
    new Response("1", {
      headers: { "Cache-Control": "max-age=60" },
    }),
  );

  return json(
    {
      ok: true,
      feedback_id: feedbackId,
      pack_url: packUrl,
      number: issueNumber || null,
      html_url: issueHtmlUrl || null,
      logs_url: logsUrl,
      media: mediaEntries,
    },
    201,
  );
}

function parseFeedbackMedia(rawMedia) {
  if (rawMedia == null) {
    return { ok: true, items: [] };
  }
  if (!Array.isArray(rawMedia)) {
    return { ok: false, error: "invalid_media" };
  }
  if (rawMedia.length > MAX_FEEDBACK_MEDIA_ITEMS) {
    return { ok: false, error: "too_many_media" };
  }

  const items = [];
  let totalBytes = 0;
  for (const entry of rawMedia) {
    if (!entry || typeof entry !== "object") {
      return { ok: false, error: "invalid_media_item" };
    }
    const contentType = String(entry.content_type || entry.contentType || "")
      .trim()
      .toLowerCase();
    const ext = FEEDBACK_MEDIA_TYPES.get(contentType);
    if (!ext) {
      return { ok: false, error: "unsupported_media_type" };
    }
    const b64 = String(entry.data_base64 || entry.dataBase64 || "")
      .replace(/\s+/g, "")
      .trim();
    if (!b64) {
      return { ok: false, error: "invalid_media_data" };
    }
    let bytes;
    try {
      const bin = atob(b64);
      bytes = Uint8Array.from(bin, (c) => c.charCodeAt(0));
    } catch {
      return { ok: false, error: "invalid_media_data" };
    }
    if (bytes.byteLength < 32 || bytes.byteLength > MAX_FEEDBACK_MEDIA_BYTES) {
      return { ok: false, error: "media_size_invalid" };
    }
    totalBytes += bytes.byteLength;
    if (totalBytes > MAX_FEEDBACK_MEDIA_TOTAL_BYTES) {
      return { ok: false, error: "media_total_too_large" };
    }
    items.push({
      contentType: contentType === "image/jpg" ? "image/jpeg" : contentType,
      ext,
      bytes,
    });
  }
  return { ok: true, items };
}

async function putFeedbackObject(env, objectKey, value, httpMetadata, customMetadata) {
  try {
    const meta = {};
    for (const [key, raw] of Object.entries(customMetadata || {})) {
      const text = String(raw ?? "").slice(0, 120);
      if (text) meta[key] = text;
    }
    await env.RELEASES.put(objectKey, value, {
      httpMetadata,
      customMetadata: meta,
    });
    return { ok: true };
  } catch (err) {
    return {
      ok: false,
      detail:
        err instanceof Error
          ? err.message.slice(0, 200)
          : String(err).slice(0, 200),
    };
  }
}

async function handleFeedbackMetaGet(request, env, rawId) {
  const feedbackId = decodeURIComponent(rawId || "").trim();
  if (!FEEDBACK_ID_RE.test(feedbackId)) {
    return json({ error: "invalid_feedback_id" }, 400);
  }
  if (!env.RELEASES) {
    return json({ error: "feedback_storage_unavailable" }, 503);
  }

  const obj = await env.RELEASES.get(
    `${R2_FEEDBACK_PREFIX}/${feedbackId}/meta.json`,
  );
  if (!obj) {
    return json({ error: "feedback_not_found" }, 404);
  }
  return feedbackObjectResponse(request, obj, {
    contentType: "application/json; charset=utf-8",
    filename: `cozyting-feedback-${feedbackId}-meta.json`,
  });
}

async function handleFeedbackLogsGet(request, env, rawId) {
  const feedbackId = decodeURIComponent(rawId || "").trim();
  if (!FEEDBACK_ID_RE.test(feedbackId)) {
    return json({ error: "invalid_feedback_id" }, 400);
  }
  if (!env.RELEASES) {
    return json({ error: "feedback_storage_unavailable" }, 503);
  }

  const obj = await env.RELEASES.get(
    `${R2_FEEDBACK_PREFIX}/${feedbackId}/logs.txt`,
  );
  if (!obj) {
    return json({ error: "logs_not_found" }, 404);
  }
  return feedbackObjectResponse(request, obj, {
    contentType: "text/plain; charset=utf-8",
    filename: `cozyting-feedback-${feedbackId}-logs.txt`,
  });
}

async function handleFeedbackMediaGet(request, env, rawId, rawName) {
  const feedbackId = decodeURIComponent(rawId || "").trim();
  const name = decodeURIComponent(rawName || "").trim();
  if (!FEEDBACK_ID_RE.test(feedbackId)) {
    return json({ error: "invalid_feedback_id" }, 400);
  }
  if (!FEEDBACK_MEDIA_NAME_RE.test(name)) {
    return json({ error: "invalid_media_name" }, 400);
  }
  if (!env.RELEASES) {
    return json({ error: "feedback_storage_unavailable" }, 503);
  }

  const obj = await env.RELEASES.get(
    `${R2_FEEDBACK_PREFIX}/${feedbackId}/media/${name}`,
  );
  if (!obj) {
    return json({ error: "media_not_found" }, 404);
  }

  const lower = name.toLowerCase();
  let contentType = "application/octet-stream";
  if (lower.endsWith(".png")) contentType = "image/png";
  else if (lower.endsWith(".webp")) contentType = "image/webp";
  else contentType = "image/jpeg";

  return feedbackObjectResponse(request, obj, {
    contentType,
    filename: `cozyting-feedback-${feedbackId}-${name}`,
  });
}

async function handleFeedbackByIssueGet(request, env, rawNumber) {
  const issueNumber = Number(rawNumber);
  if (!Number.isFinite(issueNumber) || issueNumber <= 0) {
    return json({ error: "invalid_issue_number" }, 400);
  }
  if (!env.RELEASES) {
    return json({ error: "feedback_storage_unavailable" }, 503);
  }

  const pointer = await env.RELEASES.get(
    `${R2_FEEDBACK_PREFIX}/by-issue/${issueNumber}.json`,
  );
  if (!pointer) {
    return json({ error: "feedback_not_found" }, 404);
  }

  let pointerJson;
  try {
    pointerJson = JSON.parse(await pointer.text());
  } catch {
    return json({ error: "feedback_index_corrupt" }, 502);
  }

  const feedbackId = String(pointerJson.feedback_id || "").trim();
  if (!FEEDBACK_ID_RE.test(feedbackId)) {
    return json({ error: "feedback_index_corrupt" }, 502);
  }

  const metaObj = await env.RELEASES.get(
    `${R2_FEEDBACK_PREFIX}/${feedbackId}/meta.json`,
  );
  if (!metaObj) {
    // 索引在、包 meta 缺失时仍返回指针，便于排障
    return json({
      ...pointerJson,
      warning: "meta_missing",
    });
  }
  return feedbackObjectResponse(request, metaObj, {
    contentType: "application/json; charset=utf-8",
    filename: `cozyting-feedback-${feedbackId}-meta.json`,
  });
}

function feedbackObjectResponse(request, obj, { contentType, filename }) {
  const headers = new Headers();
  headers.set(
    "Content-Type",
    obj.httpMetadata?.contentType || contentType,
  );
  headers.set(
    "Content-Disposition",
    obj.httpMetadata?.contentDisposition ||
      `inline; filename="${filename.replace(/"/g, "")}"`,
  );
  headers.set("Cache-Control", "private, max-age=300");
  headers.set("X-Content-Type-Options", "nosniff");
  if (obj.size != null) {
    headers.set("Content-Length", String(obj.size));
  }
  if (request.method === "HEAD") {
    return new Response(null, { status: 200, headers });
  }
  return new Response(obj.body, { status: 200, headers });
}

function sanitizeLine(value, max) {
  return String(value || "")
    .replace(/[\r\n\t]+/g, " ")
    .trim()
    .slice(0, max);
}

function buildFeedbackLabels(category) {
  const labels = ["user-feedback"];
  if (category === "bug") labels.push("bug");
  else if (category === "feature") labels.push("enhancement");
  else if (category === "compatibility") labels.push("compatibility");
  return labels;
}

function json(data, status = 200) {
  return new Response(JSON.stringify(data, null, 2), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
    },
  });
}

function methodNotAllowed(allow) {
  return new Response(JSON.stringify({ error: "method_not_allowed" }), {
    status: 405,
    headers: {
      Allow: allow,
      "Content-Type": "application/json; charset=utf-8",
    },
  });
}

function cors(response) {
  const headers = new Headers(response.headers);
  headers.set("Access-Control-Allow-Origin", "*");
  headers.set("Access-Control-Allow-Methods", "GET, HEAD, POST, OPTIONS");
  headers.set(
    "Access-Control-Allow-Headers",
    "Content-Type, If-None-Match, If-Modified-Since",
  );
  headers.set(
    "Access-Control-Expose-Headers",
    "ETag, X-CozyTing-Cache, X-CozyTing-Source",
  );
  return new Response(response.body, {
    status: response.status,
    statusText: response.statusText,
    headers,
  });
}

/**
 * 判断是否已配置任一可用的 GitHub 反馈鉴权方式：
 * 1) 优先 GitHub App（以 `<app>[bot]` 身份提交 Issue，免主号绑定与 PAT 过期）
 * 2) 兼容旧 GITHUB_TOKEN（PAT 兜底，便于零中断切换）
 */
export function hasGitHubFeedbackAuth(env) {
  const hasApp =
    Boolean(String(env?.GITHUB_APP_ID || "").trim()) &&
    Boolean(String(env?.GITHUB_APP_INSTALLATION_ID || "").trim()) &&
    Boolean(String(env?.GITHUB_APP_PRIVATE_KEY || "").trim());
  if (hasApp) return true;
  return Boolean(String(env?.GITHUB_TOKEN || "").trim());
}

/**
 * 解析用于创建 Issue 的 GitHub Bearer Token。
 * 配置完整 GitHub App 三元组时优先换取 Installation Token；否则回退 GITHUB_TOKEN。
 */
export async function resolveGitHubAuthToken(env, fetchImpl = fetch) {
  const appId = String(env?.GITHUB_APP_ID || "").trim();
  const installationId = String(env?.GITHUB_APP_INSTALLATION_ID || "").trim();
  const privateKey = String(env?.GITHUB_APP_PRIVATE_KEY || "").trim();

  if (appId && installationId && privateKey) {
    if (!/^\d+$/.test(installationId)) {
      return {
        ok: false,
        error: "github_app_config_invalid",
        detail: "GITHUB_APP_INSTALLATION_ID must be numeric",
      };
    }

    let jwt;
    try {
      jwt = await createGitHubAppJwt(appId, privateKey);
    } catch (err) {
      return {
        ok: false,
        error: "github_app_key_invalid",
        detail:
          err instanceof Error
            ? err.message.slice(0, 200)
            : String(err).slice(0, 200),
      };
    }

    const tokenRes = await fetchImpl(
      `https://api.github.com/app/installations/${installationId}/access_tokens`,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${jwt}`,
          Accept: "application/vnd.github+json",
          "User-Agent": "CozyTing-Edge-Feedback",
          "X-GitHub-Api-Version": "2022-11-28",
        },
      },
    );
    const tokenText = await tokenRes.text();
    if (!tokenRes.ok) {
      return {
        ok: false,
        error: "github_app_auth_failed",
        status: tokenRes.status,
        detail: tokenText.slice(0, 300),
      };
    }

    let parsed;
    try {
      parsed = JSON.parse(tokenText);
    } catch {
      return {
        ok: false,
        error: "github_app_auth_bad_response",
      };
    }
    const token = String(parsed?.token || "").trim();
    if (!token) {
      return {
        ok: false,
        error: "github_app_auth_bad_response",
      };
    }
    return { ok: true, token, mode: "github_app" };
  }

  const pat = String(env?.GITHUB_TOKEN || "").trim();
  if (pat) {
    return { ok: true, token: pat, mode: "pat" };
  }
  return { ok: false, error: "feedback_not_configured" };
}

/**
 * 使用 Web Crypto (RS256) 签发 GitHub App JWT（有效期 9 分钟，含 60s 时钟回拨容忍）。
 * 同时兼容 GitHub 默认下载的 PKCS#1 (`BEGIN RSA PRIVATE KEY`) 与 PKCS#8 (`BEGIN PRIVATE KEY`)。
 */
export async function createGitHubAppJwt(
  appId,
  privateKeyPem,
  nowSec = Math.floor(Date.now() / 1000),
) {
  const iss = String(appId || "").trim();
  if (!iss) {
    throw new Error("GITHUB_APP_ID is empty");
  }

  const pkcs8Der = parsePrivateKeyToPkcs8(privateKeyPem);
  const cryptoKey = await crypto.subtle.importKey(
    "pkcs8",
    pkcs8Der,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );

  const encoder = new TextEncoder();
  const header = base64UrlEncode(
    encoder.encode(JSON.stringify({ alg: "RS256", typ: "JWT" })),
  );
  const payload = base64UrlEncode(
    encoder.encode(
      JSON.stringify({
        iat: nowSec - 60,
        exp: nowSec + 540,
        iss,
      }),
    ),
  );
  const signingInput = `${header}.${payload}`;
  const sigBuf = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    cryptoKey,
    encoder.encode(signingInput),
  );
  const signature = base64UrlEncode(new Uint8Array(sigBuf));
  return `${signingInput}.${signature}`;
}

export function parsePrivateKeyToPkcs8(rawPem) {
  const normalized = String(rawPem || "")
    .replace(/\\n/g, "\n")
    .replace(/\r/g, "")
    .trim();

  const isPkcs1 = normalized.includes("-----BEGIN RSA PRIVATE KEY-----");
  const isPkcs8 = normalized.includes("-----BEGIN PRIVATE KEY-----");
  if (!isPkcs1 && !isPkcs8) {
    throw new Error(
      "Unsupported private key PEM (expected RSA PRIVATE KEY or PRIVATE KEY)",
    );
  }

  const b64 = normalized
    .replace(/-----BEGIN [A-Z0-9 ]+-----/g, "")
    .replace(/-----END [A-Z0-9 ]+-----/g, "")
    .replace(/\s+/g, "");
  if (!b64) {
    throw new Error("Empty private key PEM body");
  }

  const der = decodeBase64ToBytes(b64);
  return isPkcs1 ? pkcs1ToPkcs8(der) : der;
}

export function pkcs1ToPkcs8(pkcs1Der) {
  const version = new Uint8Array([0x02, 0x01, 0x00]);
  // SEQUENCE { OID 1.2.840.113549.1.1.1 (rsaEncryption), NULL }
  const rsaAlgId = new Uint8Array([
    0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01,
    0x01, 0x05, 0x00,
  ]);
  const octetLen = encodeDerLength(pkcs1Der.length);
  const octetHeader = new Uint8Array(1 + octetLen.length);
  octetHeader[0] = 0x04;
  octetHeader.set(octetLen, 1);

  const innerLen =
    version.length + rsaAlgId.length + octetHeader.length + pkcs1Der.length;
  const seqLen = encodeDerLength(innerLen);
  const out = new Uint8Array(1 + seqLen.length + innerLen);
  let offset = 0;
  out[offset++] = 0x30;
  out.set(seqLen, offset);
  offset += seqLen.length;
  out.set(version, offset);
  offset += version.length;
  out.set(rsaAlgId, offset);
  offset += rsaAlgId.length;
  out.set(octetHeader, offset);
  offset += octetHeader.length;
  out.set(pkcs1Der, offset);
  return out;
}

function encodeDerLength(len) {
  if (len < 0x80) {
    return new Uint8Array([len]);
  }
  const bytes = [];
  let remaining = len;
  while (remaining > 0) {
    bytes.unshift(remaining & 0xff);
    remaining >>= 8;
  }
  return new Uint8Array([0x80 | bytes.length, ...bytes]);
}

function decodeBase64ToBytes(b64) {
  const bin = atob(b64);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i += 1) {
    bytes[i] = bin.charCodeAt(i);
  }
  return bytes;
}

function base64UrlEncode(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i += 1) {
    bin += String.fromCharCode(bytes[i]);
  }
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function hexToBytes(hex) {
  if (typeof hex !== "string" || hex.length === 0 || hex.length % 2 !== 0) {
    return null;
  }
  if (!/^[0-9a-f]+$/i.test(hex)) {
    return null;
  }
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

function isSafeHttpsUrl(raw) {
  if (typeof raw !== "string" || !raw.trim()) return false;
  try {
    const parsed = new URL(raw.trim());
    return parsed.protocol === "https:";
  } catch {
    return false;
  }
}

export async function verifyGitHubWebhookSignature(
  secret,
  rawBodyBytes,
  signatureHeader,
) {
  if (!secret || !signatureHeader || !signatureHeader.startsWith("sha256=")) {
    return false;
  }
  const sigBytes = hexToBytes(signatureHeader.slice("sha256=".length).trim());
  if (!sigBytes) {
    return false;
  }
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["verify"],
  );
  return crypto.subtle.verify("HMAC", key, sigBytes, rawBodyBytes);
}

function makeDispatchDecision(dispatches) {
  return {
    action: "dispatch",
    ...dispatches[0],
    dispatches,
  };
}

function extractLabelNames(labels) {
  if (!Array.isArray(labels)) return [];
  return labels
    .map((l) =>
      String(typeof l === "string" ? l : l?.name || "")
        .trim()
        .toLowerCase(),
    )
    .filter(Boolean);
}

function isSameRepoMergedPr(pr, repo) {
  const baseRepo = pr?.base?.repo?.full_name;
  if (baseRepo !== undefined && baseRepo !== repo) {
    return false;
  }
  if (pr?.head && "repo" in pr.head) {
    if (pr.head.repo?.full_name !== repo) {
      return false;
    }
  }
  return true;
}

function hasAnnounceLabel(pr) {
  return extractLabelNames(pr?.labels).includes(OPS_MERGE_ANNOUNCE_LABEL);
}

function extractIssueNumbers(body, regex) {
  const nums = [];
  for (const match of String(body || "").matchAll(regex)) {
    const num = Number(match[1]);
    if (Number.isInteger(num) && num > 0 && !nums.includes(num)) {
      nums.push(num);
    }
  }
  return nums;
}

function extractBriefLinkedIssues(body) {
  const nums = extractIssueNumbers(body, REFS_ISSUE_RE);
  for (const num of extractIssueNumbers(body, RELATED_ISSUE_RE)) {
    if (!nums.includes(num)) {
      nums.push(num);
    }
  }
  return nums;
}

function isDependabotLogin(login) {
  const normalized = String(login || "").trim().toLowerCase();
  return (
    normalized === "dependabot[bot]" ||
    normalized === "dependabot" ||
    normalized === "dependabot-preview[bot]"
  );
}

function isDependabotPr(payload, pr) {
  return (
    isDependabotLogin(payload?.sender?.login) ||
    isDependabotLogin(pr?.user?.login)
  );
}

function shouldEmitPrQqBrief(payload, pr, { stage, linkedIssues }) {
  const prNumber = typeof pr?.number === "number" ? pr.number : null;
  if (!Number.isInteger(prNumber) || prNumber <= 0) {
    return false;
  }
  if (stage === "pr_opened" && pr?.draft === true) {
    return false;
  }
  if (isDependabotPr(payload, pr)) {
    return false;
  }
  const labels = extractLabelNames(pr?.labels);
  const title = String(pr?.title || "").trim();
  const hasAnnounce = labels.includes(OPS_MERGE_ANNOUNCE_LABEL);
  const allowAnnounceOverride = stage === "pr_merged" && hasAnnounce;

  if (!allowAnnounceOverride) {
    if (labels.some((l) => BRIEF_PR_NOISE_LABELS.has(l))) {
      return false;
    }
    if (BRIEF_NON_USER_TITLE_RE.test(title)) {
      return false;
    }
  }

  const hasLinkedIssue = Array.isArray(linkedIssues) && linkedIssues.length > 0;
  const hasUserFacingLabel = labels.some((l) =>
    BRIEF_USER_FACING_LABELS.has(l),
  );
  const hasUserFacingTitle = BRIEF_USER_TITLE_RE.test(title);
  return hasLinkedIssue || hasUserFacingLabel || hasUserFacingTitle;
}

function buildPrQqBriefDispatch(payload, pr, { stage, linkedIssues }) {
  const prNumber = pr.number;
  const prTitle = String(pr?.title || "").trim() || null;
  const prHtmlUrl = String(pr?.html_url || "").trim() || null;
  const eventKey =
    stage === "pr_opened"
      ? linkedIssues.length > 0
        ? `issue:${linkedIssues[0]}:pr_opened`
        : `pr:${prNumber}:opened`
      : `pr:${prNumber}:merged`;
  return {
    role: "ops",
    route: "qq_dev_brief",
    brief_stage: stage,
    event_key: eventKey,
    subject_key: `qq-brief-${eventKey}`,
    number: prNumber,
    issue_number: null,
    pr_number: prNumber,
    is_pr: true,
    head_sha: String(pr?.head?.sha || ""),
    head_ref: String(pr?.head?.ref || ""),
    tag_name: null,
    title: prTitle,
    html_url: prHtmlUrl,
    sender: String(payload?.sender?.login || ""),
    refs_issues: linkedIssues,
  };
}

export function classifyGitHubWebhook(event, payload, options = {}) {
  const repo = options.repo || "JasirVoriya/cozyting";
  const allowedUsers =
    options.allowedUsers instanceof Set
      ? options.allowedUsers
      : new Set(
          String(options.allowedUsers || "JasirVoriya")
            .split(",")
            .map((s) => s.trim())
            .filter(Boolean),
        );
  const enableIssueTriage =
    options.enableIssueTriage === undefined ? true : Boolean(options.enableIssueTriage);

  const repoName = payload?.repository?.full_name;
  if (repoName && repoName !== repo) {
    return { action: "ignore", reason: "wrong_repository" };
  }

  if (event === "ping") {
    return { action: "ok", reason: "ping" };
  }

  if (event === "release") {
    const releaseAction = String(payload?.action || "");
    if (releaseAction !== "published") {
      return {
        action: "ignore",
        reason: `release_action_${releaseAction || "unknown"}`,
      };
    }
    const release = payload?.release || {};
    if (release?.draft === true) {
      return { action: "ignore", reason: "release_draft_ignored" };
    }
    const tagName = String(release?.tag_name || "").trim();
    if (!tagName) {
      return { action: "ignore", reason: "release_missing_tag" };
    }
    const title = String(release?.name || "").trim() || tagName;
    const htmlUrl = String(release?.html_url || "").trim() || null;
    const sender = String(payload?.sender?.login || release?.author?.login || "");
    return makeDispatchDecision([
      {
        role: "ops",
        route: "release_published",
        subject_key: `release:${tagName}`,
        number: null,
        issue_number: null,
        pr_number: null,
        is_pr: false,
        tag_name: tagName,
        title,
        html_url: htmlUrl,
        sender,
        refs_issues: [],
      },
    ]);
  }

  if (event === "issue_comment") {
    if (payload?.action !== "created") {
      return {
        action: "ignore",
        reason: `comment_action_${payload?.action || "unknown"}`,
      };
    }
    const comment = payload?.comment || {};
    const issue = payload?.issue || {};
    const commentUser = comment?.user || {};
    const sender = String(commentUser?.login || "");
    const senderType = String(commentUser?.type || "");
    const body = String(comment?.body || "");
    const number = typeof issue?.number === "number" ? issue.number : null;
    const isPr = Boolean(issue && "pull_request" in issue && issue.pull_request);
    const issueTitle = String(issue?.title || "").trim() || null;
    const issueHtmlUrl =
      String(issue?.html_url || comment?.html_url || "").trim() || null;

    const wantsDev = DEV_MENTION_RE.test(body);
    const wantsRev = REV_MENTION_RE.test(body);
    const wantsOps = OPS_MENTION_RE.test(body);
    if (wantsDev || wantsRev || wantsOps) {
      if (!allowedUsers.has(sender)) {
        return { action: "ignore", reason: "sender_not_whitelisted" };
      }
      const dispatches = [];
      if (wantsRev) {
        if (!isPr && !wantsOps) {
          return { action: "ignore", reason: "reviewer_requires_pr" };
        }
        if (isPr) {
          dispatches.push({
            role: "reviewer",
            route: "chatops_reviewer",
            subject_key: `pr-${number}`,
            number,
            issue_number: null,
            pr_number: number,
            is_pr: true,
            issue_state: String(issue?.state || ""),
            tag_name: null,
            title: issueTitle,
            html_url: issueHtmlUrl,
            sender,
            refs_issues: [],
          });
        }
      } else if (wantsDev) {
        dispatches.push({
          role: "developer",
          route: "chatops_developer",
          subject_key: `${isPr ? "pr" : "issue"}-${number}`,
          number,
          issue_number: isPr ? null : number,
          pr_number: isPr ? number : null,
          is_pr: isPr,
          issue_state: String(issue?.state || ""),
          tag_name: null,
          title: issueTitle,
          html_url: issueHtmlUrl,
          sender,
          refs_issues: [],
        });
      }
      if (wantsOps) {
        dispatches.push({
          role: "ops",
          route: "ops_manual_trigger",
          subject_key: `${isPr ? "ops-pr" : "ops-issue"}:${number}`,
          number,
          issue_number: isPr ? null : number,
          pr_number: isPr ? number : null,
          is_pr: isPr,
          issue_state: String(issue?.state || ""),
          tag_name: null,
          title: issueTitle,
          html_url: issueHtmlUrl,
          sender,
          refs_issues: [],
        });
      }
      return makeDispatchDecision(dispatches);
    }

    if (isPr) {
      return { action: "ignore", reason: "no_chatops_mention" };
    }
    if (!enableIssueTriage) {
      return { action: "ignore", reason: "issue_triage_disabled" };
    }
    if (senderType === "Bot" || sender.endsWith("[bot]")) {
      return { action: "ignore", reason: "bot_comment_ignored" };
    }
    if (allowedUsers.has(sender)) {
      return { action: "ignore", reason: "maintainer_comment_ignored" };
    }
    return makeDispatchDecision([
      {
        role: "triage",
        route: "issue_comment_triage",
        subject_key: `issue-${number}`,
        number,
        issue_number: number,
        pr_number: null,
        is_pr: false,
        issue_state: String(issue?.state || ""),
        tag_name: null,
        title: issueTitle,
        html_url: issueHtmlUrl,
        sender,
        refs_issues: [],
      },
    ]);
  }

  if (event === "pull_request") {
    const prAction = String(payload?.action || "");
    const pr = payload?.pull_request || {};
    const prNumber = typeof pr?.number === "number" ? pr.number : null;
    const prTitle = String(pr?.title || "").trim() || null;
    const prHtmlUrl = String(pr?.html_url || "").trim() || null;

    if (
      prAction === "opened" ||
      prAction === "synchronize" ||
      prAction === "reopened"
    ) {
      const headRepo = pr?.head?.repo?.full_name;
      const baseRepo = pr?.base?.repo?.full_name;
      if (headRepo !== repo || baseRepo !== repo) {
        return { action: "ignore", reason: "external_fork_pr" };
      }
      const dispatches = [
        {
          role: "reviewer",
          route: "pr_auto_review",
          subject_key: `pr-${prNumber}`,
          number: prNumber,
          issue_number: null,
          pr_number: prNumber,
          is_pr: true,
          head_sha: String(pr?.head?.sha || ""),
          head_ref: String(pr?.head?.ref || ""),
          tag_name: null,
          title: prTitle,
          html_url: prHtmlUrl,
          sender: String(payload?.sender?.login || ""),
          refs_issues: [],
        },
      ];
      if (prAction === "opened") {
        const briefLinkedIssues = extractBriefLinkedIssues(pr?.body);
        if (
          shouldEmitPrQqBrief(payload, pr, {
            stage: "pr_opened",
            linkedIssues: briefLinkedIssues,
          })
        ) {
          dispatches.push(
            buildPrQqBriefDispatch(payload, pr, {
              stage: "pr_opened",
              linkedIssues: briefLinkedIssues,
            }),
          );
        }
      }
      return makeDispatchDecision(dispatches);
    }

    if (prAction === "ready_for_review") {
      const headRepo = pr?.head?.repo?.full_name;
      const baseRepo = pr?.base?.repo?.full_name;
      if (headRepo !== repo || baseRepo !== repo) {
        return { action: "ignore", reason: "external_fork_pr" };
      }
      const briefLinkedIssues = extractBriefLinkedIssues(pr?.body);
      if (
        !shouldEmitPrQqBrief(payload, pr, {
          stage: "pr_opened",
          linkedIssues: briefLinkedIssues,
        })
      ) {
        return { action: "ignore", reason: "pr_brief_filtered" };
      }
      return makeDispatchDecision([
        buildPrQqBriefDispatch(payload, pr, {
          stage: "pr_opened",
          linkedIssues: briefLinkedIssues,
        }),
      ]);
    }

    if (prAction === "labeled") {
      const labelName = String(payload?.label?.name || "").trim().toLowerCase();
      const sender = String(payload?.sender?.login || "");
      if (!OPS_EXPLICIT_LABELS.has(labelName)) {
        return { action: "ignore", reason: "pr_label_ignored" };
      }
      if (!allowedUsers.has(sender)) {
        return { action: "ignore", reason: "sender_not_whitelisted" };
      }
      // Adding `announce` on an unmerged PR defers to `pr_merged_update` upon merge
      // so a single PR never wakes cozyting-ops twice.
      if (labelName === OPS_MERGE_ANNOUNCE_LABEL && pr?.merged !== true) {
        return { action: "ignore", reason: "pr_announce_waits_for_merge" };
      }
      return makeDispatchDecision([
        {
          role: "ops",
          route: "ops_manual_trigger",
          subject_key: `ops-pr:${prNumber}`,
          number: prNumber,
          issue_number: null,
          pr_number: prNumber,
          is_pr: true,
          head_sha: String(pr?.head?.sha || ""),
          head_ref: String(pr?.head?.ref || ""),
          tag_name: null,
          title: prTitle,
          html_url: prHtmlUrl,
          sender,
          refs_issues: [],
        },
      ]);
    }

    if (prAction === "closed" && pr?.merged === true) {
      const body = String(pr?.body || "");
      const refsIssues = extractIssueNumbers(body, REFS_ISSUE_RE);
      const briefLinkedIssues = extractBriefLinkedIssues(body);
      const dispatches = [];
      if (refsIssues.length > 0) {
        dispatches.push({
          role: "triage",
          route: "pr_merged_writeback",
          subject_key: `pr-${prNumber}`,
          number: prNumber,
          issue_number: null,
          pr_number: prNumber,
          is_pr: true,
          head_sha: String(pr?.head?.sha || ""),
          head_ref: String(pr?.head?.ref || ""),
          tag_name: null,
          title: prTitle,
          html_url: prHtmlUrl,
          sender: String(payload?.sender?.login || ""),
          refs_issues: refsIssues,
        });
      }
      const sameRepo = isSameRepoMergedPr(pr, repo);
      if (sameRepo && hasAnnounceLabel(pr)) {
        dispatches.push({
          role: "ops",
          route: "pr_merged_update",
          subject_key: `ops-pr:${prNumber}`,
          number: prNumber,
          issue_number: null,
          pr_number: prNumber,
          is_pr: true,
          head_sha: String(pr?.head?.sha || ""),
          head_ref: String(pr?.head?.ref || ""),
          tag_name: null,
          title: prTitle,
          html_url: prHtmlUrl,
          sender: String(payload?.sender?.login || ""),
          refs_issues: refsIssues,
        });
      }
      if (
        sameRepo &&
        shouldEmitPrQqBrief(payload, pr, {
          stage: "pr_merged",
          linkedIssues: briefLinkedIssues,
        })
      ) {
        dispatches.push(
          buildPrQqBriefDispatch(payload, pr, {
            stage: "pr_merged",
            linkedIssues: briefLinkedIssues,
          }),
        );
      }
      if (dispatches.length === 0) {
        return {
          action: "ignore",
          reason: sameRepo ? "no_refs_issues" : "external_fork_pr",
        };
      }
      return makeDispatchDecision(dispatches);
    }

    return { action: "ignore", reason: `pr_action_${prAction || "unknown"}` };
  }

  if (event === "issues") {
    const issueAction = String(payload?.action || "");
    const issue = payload?.issue || {};
    const issueNumber = typeof issue?.number === "number" ? issue.number : null;
    const issueTitle = String(issue?.title || "").trim() || null;
    const issueHtmlUrl = String(issue?.html_url || "").trim() || null;

    if (issueAction === "labeled") {
      const labelName = String(payload?.label?.name || "").trim().toLowerCase();
      const sender = String(payload?.sender?.login || "");
      if (OPS_EXPLICIT_LABELS.has(labelName)) {
        if (!allowedUsers.has(sender)) {
          return { action: "ignore", reason: "sender_not_whitelisted" };
        }
        return makeDispatchDecision([
          {
            role: "ops",
            route: "ops_manual_trigger",
            subject_key: `ops-issue:${issueNumber}`,
            number: issueNumber,
            issue_number: issueNumber,
            pr_number: null,
            is_pr: false,
            issue_state: String(issue?.state || "open"),
            tag_name: null,
            title: issueTitle,
            html_url: issueHtmlUrl,
            sender,
            refs_issues: [],
          },
        ]);
      }

      if (labelName === BRIEF_CONFIRMED_LABEL) {
        const isPr = Boolean(
          issue && "pull_request" in issue && issue.pull_request,
        );
        if (isPr) {
          return { action: "ignore", reason: "issue_is_pull_request" };
        }
        if (!Number.isInteger(issueNumber) || issueNumber <= 0) {
          return { action: "ignore", reason: "missing_issue_number" };
        }
        const senderAllowed =
          allowedUsers.has(sender) ||
          BRIEF_CONFIRMED_TRUSTED_BOTS.has(sender.toLowerCase());
        if (!senderAllowed) {
          return { action: "ignore", reason: "sender_not_whitelisted" };
        }
        const issueState = String(issue?.state || "open").toLowerCase();
        if (issueState !== "open") {
          return { action: "ignore", reason: "issue_not_open" };
        }
        const issueLabels = extractLabelNames(issue?.labels);
        if (issueLabels.some((l) => BRIEF_ISSUE_NOISE_LABELS.has(l))) {
          return { action: "ignore", reason: "issue_noise_label_excluded" };
        }
        const eventKey = `issue:${issueNumber}:confirmed`;
        return makeDispatchDecision([
          {
            role: "ops",
            route: "qq_dev_brief",
            brief_stage: "confirmed",
            event_key: eventKey,
            subject_key: `qq-brief-${eventKey}`,
            number: issueNumber,
            issue_number: issueNumber,
            pr_number: null,
            is_pr: false,
            issue_state: String(issue?.state || "open"),
            tag_name: null,
            title: issueTitle,
            html_url: issueHtmlUrl,
            sender,
            refs_issues: [issueNumber],
          },
        ]);
      }

      return { action: "ignore", reason: "issue_label_ignored" };
    }

    if (issueAction !== "opened" && issueAction !== "reopened") {
      return { action: "ignore", reason: `issue_action_${issueAction || "unknown"}` };
    }
    if (!enableIssueTriage) {
      return { action: "ignore", reason: "issue_triage_disabled" };
    }
    return makeDispatchDecision([
      {
        role: "triage",
        route: "issue_triage",
        subject_key: `issue-${issueNumber}`,
        number: issueNumber,
        issue_number: issueNumber,
        pr_number: null,
        is_pr: false,
        issue_state: String(issue?.state || "open"),
        tag_name: null,
        title: issueTitle,
        html_url: issueHtmlUrl,
        sender: String(payload?.sender?.login || ""),
        refs_issues: [],
      },
    ]);
  }

  return { action: "ignore", reason: `unhandled_event_${event}` };
}

function resolveOrcaRoleWebhookUrl(env, role) {
  if (role === "triage") return String(env?.ORCA_TRIAGE_WEBHOOK_URL || "").trim();
  if (role === "developer") {
    return String(env?.ORCA_DEVELOPER_WEBHOOK_URL || "").trim();
  }
  if (role === "reviewer") {
    return String(env?.ORCA_REVIEWER_WEBHOOK_URL || "").trim();
  }
  if (role === "ops") {
    return String(env?.ORCA_OPS_WEBHOOK_URL || "").trim();
  }
  return "";
}

function isOptionalWebhookRole(role) {
  return role === "ops";
}

function buildWebhookEnvelope(deliveryId, event, repo, target, payload) {
  return {
    cozyting_route: {
      delivery_id: deliveryId,
      event,
      route: target.route,
      role: target.role,
      repo,
      subject_key: target.subject_key,
      brief_stage: target.brief_stage ?? null,
      event_key: target.event_key ?? null,
      number: target.number ?? null,
      issue_number: target.issue_number ?? null,
      pr_number: target.pr_number ?? null,
      is_pr: Boolean(target.is_pr),
      issue_state: target.issue_state ?? null,
      head_sha: target.head_sha ?? null,
      head_ref: target.head_ref ?? null,
      sender: target.sender ?? null,
      refs_issues: target.refs_issues || [],
      tag_name: target.tag_name ?? null,
      title: target.title ?? null,
      html_url: target.html_url ?? null,
    },
    untrusted_github_payload: payload,
  };
}

export async function handleGitHubWebhook(request, env, options = {}) {
  const fetchImpl = options.fetchImpl || fetch;
  const cache = options.cache || (typeof caches !== "undefined" ? caches.default : null);

  const secret = String(env?.GITHUB_WEBHOOK_SECRET || "").trim();
  if (!secret) {
    return json({ error: "webhook_not_configured" }, 503);
  }

  const contentLength = Number(request.headers.get("content-length") || "0");
  if (contentLength > MAX_WEBHOOK_BODY_BYTES) {
    return json({ error: "payload_too_large" }, 413);
  }

  const rawBuf = await request.arrayBuffer();
  if (rawBuf.byteLength === 0 || rawBuf.byteLength > MAX_WEBHOOK_BODY_BYTES) {
    return json({ error: "invalid_payload_size" }, 400);
  }

  const sigHeader = request.headers.get("x-hub-signature-256") || "";
  const validSig = await verifyGitHubWebhookSignature(secret, rawBuf, sigHeader);
  if (!validSig) {
    return json({ error: "invalid_signature" }, 401);
  }

  const event = (request.headers.get("x-github-event") || "").trim();
  const deliveryId = (request.headers.get("x-github-delivery") || "").trim();
  if (!event || !deliveryId) {
    return json({ error: "missing_github_headers" }, 400);
  }

  let payload;
  try {
    payload = JSON.parse(new TextDecoder().decode(rawBuf));
  } catch {
    return json({ error: "invalid_json" }, 400);
  }

  const dedupeKey = cache
    ? new Request(`https://webhook-dedupe.local/${encodeURIComponent(deliveryId)}`)
    : null;
  if (cache && dedupeKey) {
    const hit = await cache.match(dedupeKey);
    if (hit) {
      return json({
        status: "duplicate",
        event,
        delivery: deliveryId,
      });
    }
  }

  const repo = String(env?.GITHUB_REPO || "JasirVoriya/cozyting").trim();
  const enableIssueTriage =
    String(env?.ENABLE_ISSUE_TRIAGE ?? "true").trim().toLowerCase() !== "false";
  const decision = classifyGitHubWebhook(event, payload, {
    repo,
    allowedUsers: env?.CHATOPS_ALLOWED_USERS || "JasirVoriya",
    enableIssueTriage,
  });

  if (decision.action === "ok") {
    return json({ status: "ok", event, delivery: deliveryId });
  }

  if (decision.action === "ignore") {
    if (cache && dedupeKey) {
      await cache.put(
        dedupeKey,
        new Response("1", {
          headers: { "Cache-Control": `max-age=${WEBHOOK_DEDUPE_TTL_SECONDS}` },
        }),
      );
    }
    return json({
      status: "ignored",
      event,
      delivery: deliveryId,
      reason: decision.reason,
    });
  }

  const targets =
    Array.isArray(decision.dispatches) && decision.dispatches.length > 0
      ? decision.dispatches
      : [decision];

  const deliverable = [];
  const skipped = [];
  for (const target of targets) {
    const targetUrl = resolveOrcaRoleWebhookUrl(env, target.role);
    if (!isSafeHttpsUrl(targetUrl)) {
      if (isOptionalWebhookRole(target.role)) {
        skipped.push({
          role: target.role,
          route: target.route,
          subject_key: target.subject_key,
          ...(target.brief_stage ? { brief_stage: target.brief_stage } : {}),
          ...(target.event_key ? { event_key: target.event_key } : {}),
          reason: targetUrl
            ? "ops_webhook_invalid_url"
            : "ops_webhook_not_configured",
        });
        continue;
      }
      return json(
        {
          error: "orca_webhook_not_configured",
          role: target.role,
          route: target.route,
        },
        503,
      );
    }
    deliverable.push({ target, targetUrl });
  }

  if (deliverable.length === 0) {
    if (cache && dedupeKey) {
      await cache.put(
        dedupeKey,
        new Response("1", {
          headers: { "Cache-Control": `max-age=${WEBHOOK_DEDUPE_TTL_SECONDS}` },
        }),
      );
    }
    return json({
      status: "skipped",
      event,
      delivery: deliveryId,
      reason: skipped[0]?.reason || "ops_webhook_not_configured",
      skipped,
    });
  }

  const outcomes = await Promise.all(
    deliverable.map(async ({ target, targetUrl }) => {
      const envelope = buildWebhookEnvelope(
        deliveryId,
        event,
        repo,
        target,
        payload,
      );
      let forwardRes;
      try {
        forwardRes = await fetchImpl(targetUrl, {
          method: "POST",
          headers: {
            "Content-Type": "application/json; charset=utf-8",
            "User-Agent": "CozyTing-Edge-Webhook-Gate/1.0",
            "X-GitHub-Event": event,
            "X-GitHub-Delivery": deliveryId,
          },
          body: JSON.stringify(envelope),
        });
      } catch {
        return {
          ok: false,
          error: "orca_forward_failed",
          target,
        };
      }
      if (!forwardRes.ok) {
        return {
          ok: false,
          error: "orca_forward_rejected",
          status: forwardRes.status,
          target,
        };
      }
      return {
        ok: true,
        target,
      };
    }),
  );

  const forwarded = [];
  const failed = [];
  for (const outcome of outcomes) {
    if (outcome.ok) {
      forwarded.push({
        role: outcome.target.role,
        route: outcome.target.route,
        subject_key: outcome.target.subject_key,
        ...(outcome.target.brief_stage
          ? { brief_stage: outcome.target.brief_stage }
          : {}),
        ...(outcome.target.event_key
          ? { event_key: outcome.target.event_key }
          : {}),
      });
    } else {
      failed.push({
        error: outcome.error,
        ...(outcome.status !== undefined ? { status: outcome.status } : {}),
        role: outcome.target.role,
        route: outcome.target.route,
      });
    }
  }

  const requiredFailure = failed.find((f) => !isOptionalWebhookRole(f.role));
  if (requiredFailure || forwarded.length === 0) {
    const primaryFailure = requiredFailure || failed[0];
    return json(primaryFailure, 502);
  }

  if (cache && dedupeKey) {
    await cache.put(
      dedupeKey,
      new Response("1", {
        headers: { "Cache-Control": `max-age=${WEBHOOK_DEDUPE_TTL_SECONDS}` },
      }),
    );
  }

  const primary = forwarded[0];
  return json(
    {
      status: "forwarded",
      event,
      delivery: deliveryId,
      role: primary.role,
      route: primary.route,
      subject_key: primary.subject_key,
      forwarded,
      ...(skipped.length > 0 ? { skipped } : {}),
      ...(failed.length > 0 ? { failed } : {}),
    },
    202,
  );
}
