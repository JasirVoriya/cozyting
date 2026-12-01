import test from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync, createVerify } from "node:crypto";
import {
  createGitHubAppJwt,
  hasGitHubFeedbackAuth,
  resolveGitHubAuthToken,
} from "../src/worker.js";

const { publicKey, privateKey } = generateKeyPairSync("rsa", {
  modulusLength: 2048,
});
const pkcs1Pem = privateKey.export({ type: "pkcs1", format: "pem" }).toString();
const pkcs8Pem = privateKey.export({ type: "pkcs8", format: "pem" }).toString();
const publicPem = publicKey.export({ type: "spki", format: "pem" }).toString();

function verifyRs256Jwt(jwt) {
  const parts = jwt.split(".");
  assert.equal(parts.length, 3, "JWT must have 3 dot-separated parts");
  const [headerB64, payloadB64, sigB64] = parts;
  const header = JSON.parse(Buffer.from(headerB64, "base64url").toString("utf8"));
  const payload = JSON.parse(Buffer.from(payloadB64, "base64url").toString("utf8"));

  const verifier = createVerify("RSA-SHA256");
  verifier.update(`${headerB64}.${payloadB64}`);
  verifier.end();
  const ok = verifier.verify(publicPem, Buffer.from(sigB64, "base64url"));
  assert.equal(ok, true, "JWT RS256 signature must verify against public key");
  return { header, payload };
}

test("createGitHubAppJwt signs valid RS256 JWT from PKCS#1 PEM (GitHub default)", async () => {
  const nowSec = 1_700_000_000;
  const jwt = await createGitHubAppJwt("123456", pkcs1Pem, nowSec);
  const { header, payload } = verifyRs256Jwt(jwt);

  assert.deepEqual(header, { alg: "RS256", typ: "JWT" });
  assert.deepEqual(payload, {
    iat: nowSec - 60,
    exp: nowSec + 540,
    iss: "123456",
  });
});

test("createGitHubAppJwt signs valid RS256 JWT from PKCS#8 PEM and escaped newlines", async () => {
  const nowSec = 1_700_000_123;
  const singleLinePem = pkcs8Pem.replace(/\n/g, "\\n");
  const jwt = await createGitHubAppJwt("987654", singleLinePem, nowSec);
  const { header, payload } = verifyRs256Jwt(jwt);

  assert.deepEqual(header, { alg: "RS256", typ: "JWT" });
  assert.equal(payload.iss, "987654");
});

test("hasGitHubFeedbackAuth detects GitHub App triad or PAT fallback", () => {
  assert.equal(hasGitHubFeedbackAuth({}), false);
  assert.equal(hasGitHubFeedbackAuth({ GITHUB_APP_ID: "123" }), false);
  assert.equal(
    hasGitHubFeedbackAuth({
      GITHUB_APP_ID: "123",
      GITHUB_APP_INSTALLATION_ID: "456",
      GITHUB_APP_PRIVATE_KEY: pkcs1Pem,
    }),
    true,
  );
  assert.equal(hasGitHubFeedbackAuth({ GITHUB_TOKEN: "ghp_example" }), true);
});

test("resolveGitHubAuthToken prefers GitHub App installation token over PAT", async () => {
  let calledUrl = "";
  let calledAuth = "";
  const mockFetch = async (url, init) => {
    calledUrl = url;
    calledAuth = init.headers.Authorization;
    return new Response(
      JSON.stringify({ token: "ghs_mock_installation_token" }),
      { status: 201, headers: { "Content-Type": "application/json" } },
    );
  };

  const res = await resolveGitHubAuthToken(
    {
      GITHUB_APP_ID: "123456",
      GITHUB_APP_INSTALLATION_ID: "7890123",
      GITHUB_APP_PRIVATE_KEY: pkcs1Pem,
      GITHUB_TOKEN: "ghp_legacy_fallback",
    },
    mockFetch,
  );

  assert.equal(res.ok, true);
  assert.equal(res.mode, "github_app");
  assert.equal(res.token, "ghs_mock_installation_token");
  assert.equal(
    calledUrl,
    "https://api.github.com/app/installations/7890123/access_tokens",
  );
  assert.ok(calledAuth.startsWith("Bearer "));
  verifyRs256Jwt(calledAuth.slice("Bearer ".length));
});

test("resolveGitHubAuthToken falls back to PAT when GitHub App vars are absent", async () => {
  const res = await resolveGitHubAuthToken({
    GITHUB_TOKEN: "ghp_legacy_fallback",
  });
  assert.deepEqual(res, {
    ok: true,
    token: "ghp_legacy_fallback",
    mode: "pat",
  });
});

test("resolveGitHubAuthToken rejects non-numeric installation id and invalid PEM", async () => {
  const badInstall = await resolveGitHubAuthToken({
    GITHUB_APP_ID: "123",
    GITHUB_APP_INSTALLATION_ID: "not-a-number",
    GITHUB_APP_PRIVATE_KEY: pkcs1Pem,
  });
  assert.equal(badInstall.ok, false);
  assert.equal(badInstall.error, "github_app_config_invalid");

  const badPem = await resolveGitHubAuthToken({
    GITHUB_APP_ID: "123",
    GITHUB_APP_INSTALLATION_ID: "456",
    GITHUB_APP_PRIVATE_KEY: "not-a-pem",
  });
  assert.equal(badPem.ok, false);
  assert.equal(badPem.error, "github_app_key_invalid");
});
