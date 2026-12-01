/**
 * CozyTing edge worker — P0
 *
 * GET  /health
 * GET  /v1/update.json          代理并改写 download_url → 本 Worker 下载入口
 * GET  /v1/download/latest      按 stable 渠道最新 arm64 APK 从 R2 下发（缺则回源 GitHub 302）
 * GET  /v1/download/:tag/:name  按 R2 键 android/:tag/:name 下发（缺则回源 GitHub 302）
 *
 * 投送业务仍纯局域网；本 Worker 仅服务「用户主动的更新检查 / 安装包下载」。
 */

const GITHUB_DOWNLOAD_RE =
  /https:\/\/github\.com\/JasirVoriya\/cozyting\/releases\/download\/([^/"\s]+)\/([^/"\s]+)/g;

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
            service: "cozyting-edge",
            routes: [
              "GET /v1/update.json",
              "GET /v1/download/latest",
              "GET /v1/download/:tag/:filename",
            ],
          }),
        );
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
  headers.set("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
  headers.set("Access-Control-Allow-Headers", "Content-Type, If-None-Match, If-Modified-Since");
  headers.set("Access-Control-Expose-Headers", "ETag, X-CozyTing-Cache, X-CozyTing-Source");
  return new Response(response.body, {
    status: response.status,
    statusText: response.statusText,
    headers,
  });
}
