/**
 * CozyTing edge worker — P0/P1
 *
 * GET  /health
 * GET  /v1/update.json          代理并改写 download_url → 本 Worker 下载入口
 * GET  /v1/download/latest      按 stable 渠道最新 arm64 APK 从 R2 下发（缺则回源 GitHub 302）
 * GET  /v1/download/:tag/:name  按 R2 键 android/:tag/:name 下发（缺则回源 GitHub 302）
 * POST /v1/feedback             用户主动反馈 → 代开 GitHub Issue（需 GITHUB_TOKEN）
 * GET  /v1/feedback-logs/:id    读取反馈附带日志（存 R2；Issue 内只放链接）
 *
 * 投送业务仍纯局域网；本 Worker 仅服务「用户主动的更新检查 / 安装包下载 / 反馈」。
 */

const GITHUB_DOWNLOAD_RE =
  /https:\/\/github\.com\/JasirVoriya\/cozyting\/releases\/download\/([^/"\s]+)\/([^/"\s]+)/g;

// 日志改存 R2 后允许接近本机轮转全量（runtime/core/ops + .1）；硬顶防异常撑爆
const MAX_FEEDBACK_BODY_BYTES = 2 * 1024 * 1024;
const MAX_FEEDBACK_DESC = 4000;
const MAX_FEEDBACK_LOGS = 1_500_000;
const FEEDBACK_CATEGORIES = new Set(["bug", "compatibility", "feature", "other"]);
const FEEDBACK_LOG_ID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const R2_FEEDBACK_LOG_PREFIX = "feedback-logs";

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      return cors(new Response(null, { status: 204 }));
    }

    try {
      if (url.pathname === "/health" || url.pathname === "/") {
        return cors(
          json({
            ok: true,
            service: "cozyting-api",
            routes: [
              "GET /v1/update.json",
              "GET /v1/download/latest",
              "GET /v1/download/:tag/:filename",
              "POST /v1/feedback",
              "GET /v1/feedback-logs/:id",
            ],
          }),
        );
      }

      if (url.pathname === "/v1/feedback") {
        if (request.method !== "POST") {
          return cors(methodNotAllowed("POST, OPTIONS"));
        }
        return cors(await handleFeedback(request, env, url.origin));
      }

      const feedbackLog = url.pathname.match(/^\/v1\/feedback-logs\/([^/]+)$/);
      if (feedbackLog) {
        if (request.method !== "GET" && request.method !== "HEAD") {
          return cors(methodNotAllowed("GET, HEAD, OPTIONS"));
        }
        return cors(await handleFeedbackLogGet(request, env, feedbackLog[1]));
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

      return cors(json({ error: "not_found" }, 404));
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

async function handleDownloadTagged(request, env, tag, name) {
  if (!isSafePathSegment(tag) || !isSafePathSegment(name)) {
    return json({ error: "invalid_path" }, 400);
  }

  const prefix = (env.R2_ANDROID_PREFIX || "android").replace(/\/+$/, "");
  const key = `${prefix}/${tag}/${name}`;
  const object = await env.RELEASES.get(key);

  if (object) {
    const headers = new Headers();
    object.writeHttpMetadata(headers);
    headers.set("etag", object.httpEtag);
    headers.set(
      "Content-Type",
      object.httpMetadata?.contentType ||
        "application/vnd.android.package-archive",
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
  if (!env.GITHUB_TOKEN) {
    return json({ error: "feedback_not_configured" }, 503);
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
  const rateHit = await caches.default.match(new Request("https://rate.local/" + rateKey));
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
  const deviceName = sanitizeLine(
    data.device_name || data.device_model,
    120,
  );
  const marketName = sanitizeLine(data.market_name, 120);
  const brand = sanitizeLine(data.brand, 60);
  const manufacturer = sanitizeLine(data.manufacturer, 60);
  const modelCode = sanitizeLine(data.model || data.device_model, 80);
  const oemRom = sanitizeLine(data.oem_rom, 160);
  const buildDisplay = sanitizeLine(data.build_display, 160);
  const platform = sanitizeLine(data.platform, 40) || "android";
  const androidRelease = sanitizeLine(data.android_release, 40);
  const androidSdk = Number(data.android_sdk);
  const logs = typeof data.logs === "string" ? data.logs.slice(0, MAX_FEEDBACK_LOGS) : "";

  let logsLink = "";
  let logsChars = 0;
  if (logs) {
    if (!env.RELEASES) {
      return json({ error: "feedback_log_storage_unavailable" }, 503);
    }
    const logId = crypto.randomUUID();
    const objectKey = `${R2_FEEDBACK_LOG_PREFIX}/${logId}.txt`;
    const stored = await storeFeedbackLogs(env, objectKey, logs, {
      category,
      platform,
      appVersion,
      deviceName,
    });
    if (!stored.ok) {
      return json({ error: "feedback_log_store_failed", detail: stored.detail }, 502);
    }
    logsChars = logs.length;
    logsLink = `${origin}/v1/feedback-logs/${logId}`;
  }

  const titleDevice = deviceName || modelCode || "unknown";
  const title = `[反馈/${category}] ${titleDevice} · ${description.slice(0, 48)}`;
  const body = [
    "## 用户反馈（App 内一键上报）",
    "",
    `- **类型**: \`${category}\``,
    `- **平台**: ${platform}`,
    `- **App 版本**: ${appVersion || "n/a"}${Number.isFinite(appVersionCode) && appVersionCode > 0 ? ` (${appVersionCode})` : ""}`,
    `- **设备商品名**: ${deviceName || "n/a"}`,
    marketName ? `- **market_name**: ${marketName}` : null,
    `- **品牌 / 型号**: ${[brand || manufacturer, modelCode].filter(Boolean).join(" · ") || "n/a"}`,
    `- **OEM ROM**: ${oemRom || "n/a"}`,
    `- **Android**: ${androidRelease || "n/a"} (SDK ${Number.isFinite(androidSdk) ? androidSdk : "n/a"})`,
    buildDisplay ? `- **Build.DISPLAY**: ${buildDisplay}` : null,
    "",
    "### 问题描述",
    "",
    description,
    "",
    logsLink
      ? [
          "### 附带日志",
          "",
          `- 完整日志已存边缘对象存储（约 ${logsChars} 字符），**不内嵌正文**以免 Issue 过长。`,
          `- 查看：${logsLink}`,
          "",
        ].join("\n")
      : "_未附带日志_",
    "",
    "> 本 Issue 由 Cloudflare Worker 代开；用户无 GitHub 账号亦可提交。日志链接为随机 UUID，请勿公开传播。",
  ]
    .filter((line) => line !== null)
    .join("\n");

  const repo = env.GITHUB_REPO || "JasirVoriya/cozyting";
  const ghRes = await fetch(`https://api.github.com/repos/${repo}/issues`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${env.GITHUB_TOKEN}`,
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
      },
      502,
    );
  }

  // 每 IP 约 60s 一条，防刷
  await caches.default.put(
    new Request("https://rate.local/" + rateKey),
    new Response("1", {
      headers: { "Cache-Control": "max-age=60" },
    }),
  );

  let issue;
  try {
    issue = JSON.parse(ghText);
  } catch {
    return json({ error: "github_bad_response" }, 502);
  }

  return json(
    {
      ok: true,
      number: issue.number,
      html_url: issue.html_url,
      logs_url: logsLink || null,
    },
    201,
  );
}

async function storeFeedbackLogs(env, objectKey, logs, meta) {
  try {
    await env.RELEASES.put(objectKey, logs, {
      httpMetadata: {
        contentType: "text/plain; charset=utf-8",
        contentDisposition: `inline; filename="cozyting-feedback-${objectKey.split("/").pop()}"`,
      },
      customMetadata: {
        category: String(meta.category || "").slice(0, 40),
        platform: String(meta.platform || "").slice(0, 40),
        app_version: String(meta.appVersion || "").slice(0, 80),
        device_name: String(meta.deviceName || "").slice(0, 120),
        stored_at: new Date().toISOString(),
      },
    });
    return { ok: true };
  } catch (err) {
    return {
      ok: false,
      detail: err instanceof Error ? err.message.slice(0, 200) : String(err).slice(0, 200),
    };
  }
}

async function handleFeedbackLogGet(request, env, rawId) {
  const id = decodeURIComponent(rawId || "").trim();
  if (!FEEDBACK_LOG_ID_RE.test(id)) {
    return json({ error: "invalid_log_id" }, 400);
  }
  if (!env.RELEASES) {
    return json({ error: "feedback_log_storage_unavailable" }, 503);
  }

  const objectKey = `${R2_FEEDBACK_LOG_PREFIX}/${id}.txt`;
  const obj = await env.RELEASES.get(objectKey);
  if (!obj) {
    return json({ error: "log_not_found" }, 404);
  }

  const headers = new Headers();
  headers.set("Content-Type", "text/plain; charset=utf-8");
  headers.set(
    "Content-Disposition",
    `inline; filename="cozyting-feedback-${id}.txt"`,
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
