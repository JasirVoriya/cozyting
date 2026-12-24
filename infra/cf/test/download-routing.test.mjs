import test from "node:test";
import assert from "node:assert/strict";
import {
  handleDownloadTagged,
  resolveReleaseStorage,
} from "../src/worker.js";

function makeR2Bucket(objects) {
  const seenKeys = [];
  return {
    seenKeys,
    async get(key) {
      seenKeys.push(key);
      const entry = objects.get(key);
      if (!entry) return null;
      return {
        body: entry.body,
        httpEtag: entry.etag || '"test-etag"',
        httpMetadata: entry.httpMetadata || {},
        writeHttpMetadata(headers) {
          if (entry.httpMetadata?.contentType) {
            headers.set("Content-Type", entry.httpMetadata.contentType);
          }
        },
      };
    },
  };
}

test("resolveReleaseStorage maps APK to android/ and DMG to macos/", () => {
  assert.deepEqual(
    resolveReleaseStorage({}, "v0.9.15", "cozyting-v0.9.15-arm64-v8a.apk"),
    {
      key: "android/v0.9.15/cozyting-v0.9.15-arm64-v8a.apk",
      defaultContentType: "application/vnd.android.package-archive",
    },
  );
  assert.deepEqual(
    resolveReleaseStorage({}, "v0.9.15", "cozyting-v0.9.15-macos-arm64-adhoc.dmg"),
    {
      key: "macos/v0.9.15/cozyting-v0.9.15-macos-arm64-adhoc.dmg",
      defaultContentType: "application/x-apple-diskimage",
    },
  );
  assert.deepEqual(
    resolveReleaseStorage(
      { R2_MACOS_PREFIX: "apple-macos/" },
      "v0.9.15",
      "cozyting-v0.9.15-macos-arm64.dmg",
    ),
    {
      key: "apple-macos/v0.9.15/cozyting-v0.9.15-macos-arm64.dmg",
      defaultContentType: "application/x-apple-diskimage",
    },
  );
});

test("handleDownloadTagged serves macOS DMG from R2 macos/ prefix with proper headers", async () => {
  const key = "macos/v0.9.15/cozyting-v0.9.15-macos-arm64-adhoc.dmg";
  const bucket = makeR2Bucket(new Map([[key, { body: "dummy-dmg-bytes" }]]));
  const env = { RELEASES: bucket, R2_ANDROID_PREFIX: "android", R2_MACOS_PREFIX: "macos" };

  const res = await handleDownloadTagged(
    new Request("https://cozyting.pages.dev/v1/download/v0.9.15/cozyting-v0.9.15-macos-arm64-adhoc.dmg"),
    env,
    "v0.9.15",
    "cozyting-v0.9.15-macos-arm64-adhoc.dmg",
  );
  assert.equal(res.status, 200);
  assert.equal(res.headers.get("X-CozyTing-Source"), "r2");
  assert.equal(res.headers.get("Content-Type"), "application/x-apple-diskimage");
  assert.equal(
    res.headers.get("Content-Disposition"),
    'attachment; filename="cozyting-v0.9.15-macos-arm64-adhoc.dmg"',
  );
  assert.equal(await res.text(), "dummy-dmg-bytes");
  assert.deepEqual(bucket.seenKeys, [key]);
});

test("handleDownloadTagged preserves Android APK R2 routing and 302 GitHub fallback", async () => {
  const apkKey = "android/v0.9.15/cozyting-v0.9.15-arm64-v8a.apk";
  const bucket = makeR2Bucket(new Map([[apkKey, { body: "dummy-apk-bytes" }]]));
  const env = { RELEASES: bucket };

  const apkRes = await handleDownloadTagged(
    new Request("https://cozyting.pages.dev/v1/download/v0.9.15/cozyting-v0.9.15-arm64-v8a.apk", {
      method: "HEAD",
    }),
    env,
    "v0.9.15",
    "cozyting-v0.9.15-arm64-v8a.apk",
  );
  assert.equal(apkRes.status, 200);
  assert.equal(apkRes.headers.get("Content-Type"), "application/vnd.android.package-archive");
  assert.equal(apkRes.body, null);

  const missRes = await handleDownloadTagged(
    new Request("https://cozyting.pages.dev/v1/download/v0.9.15/cozyting-v0.9.15-macos-arm64.dmg"),
    env,
    "v0.9.15",
    "cozyting-v0.9.15-macos-arm64.dmg",
  );
  assert.equal(missRes.status, 302);
  assert.equal(missRes.headers.get("X-CozyTing-Source"), "github-fallback");
  assert.equal(
    missRes.headers.get("Location"),
    "https://github.com/JasirVoriya/cozyting/releases/download/v0.9.15/cozyting-v0.9.15-macos-arm64.dmg",
  );

  const badRes = await handleDownloadTagged(
    new Request("https://cozyting.pages.dev/v1/download/../etc/passwd"),
    env,
    "..",
    "passwd",
  );
  assert.equal(badRes.status, 400);
});
