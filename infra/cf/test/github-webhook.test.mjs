import test from "node:test";
import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import {
  classifyGitHubWebhook,
  handleGitHubWebhook,
  verifyGitHubWebhookSignature,
} from "../src/worker.js";

const REPO = "JasirVoriya/cozyting";
const SECRET = "test-webhook-secret-do-not-use";

function sign(bodyText, secret = SECRET) {
  return (
    "sha256=" +
    createHmac("sha256", secret).update(bodyText, "utf8").digest("hex")
  );
}

function makeCache() {
  const store = new Map();
  return {
    async match(req) {
      const hit = store.get(req.url);
      return hit ? hit.clone() : undefined;
    },
    async put(req, res) {
      store.set(req.url, res.clone());
    },
  };
}

function makeRequest(event, delivery, payload, sigOverride) {
  const body = JSON.stringify(payload);
  return new Request("https://cozyting.pages.dev/v1/github-webhook", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-GitHub-Event": event,
      "X-GitHub-Delivery": delivery,
      "X-Hub-Signature-256": sigOverride ?? sign(body),
    },
    body,
  });
}

test("verifyGitHubWebhookSignature accepts valid HMAC and rejects tampered/malformed signatures", async () => {
  const body = JSON.stringify({ hello: "world" });
  const buf = new TextEncoder().encode(body);
  assert.equal(
    await verifyGitHubWebhookSignature(SECRET, buf, sign(body)),
    true,
  );
  assert.equal(
    await verifyGitHubWebhookSignature(SECRET, buf, sign(body, "wrong")),
    false,
  );
  assert.equal(
    await verifyGitHubWebhookSignature(SECRET, buf, "sha256=not-hex"),
    false,
  );
  assert.equal(await verifyGitHubWebhookSignature(SECRET, buf, ""), false);
});

test("classifyGitHubWebhook enforces repository, whitelist, bot loop, fork PR, and merged writeback parity", () => {
  const opts = { repo: REPO, allowedUsers: "JasirVoriya", enableIssueTriage: true };

  // Wrong repo
  assert.deepEqual(
    classifyGitHubWebhook("ping", { repository: { full_name: "other/repo" } }, opts),
    { action: "ignore", reason: "wrong_repository" },
  );

  // Non-whitelisted @cozyting-developer blocked
  assert.deepEqual(
    classifyGitHubWebhook(
      "issue_comment",
      {
        action: "created",
        repository: { full_name: REPO },
        issue: { number: 12, state: "open" },
        comment: {
          user: { login: "stranger", type: "User" },
          body: "@cozyting-developer fix it",
        },
      },
      opts,
    ),
    { action: "ignore", reason: "sender_not_whitelisted" },
  );

  // Whitelisted @cozyting-developer routed
  const devChatops = classifyGitHubWebhook(
    "issue_comment",
    {
      action: "created",
      repository: { full_name: REPO },
      issue: { number: 12, state: "open" },
      comment: {
        user: { login: "JasirVoriya", type: "User" },
        body: "@cozyting-developer 请修复",
      },
    },
    opts,
  );
  assert.equal(devChatops.action, "dispatch");
  assert.equal(devChatops.role, "developer");
  assert.equal(devChatops.route, "chatops_developer");
  assert.equal(devChatops.subject_key, "issue-12");

  // Bot comment ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "issue_comment",
      {
        action: "created",
        repository: { full_name: REPO },
        issue: { number: 12, state: "open" },
        comment: {
          user: { login: "cozyting-triage[bot]", type: "Bot" },
          body: "Triage note",
        },
      },
      opts,
    ),
    { action: "ignore", reason: "bot_comment_ignored" },
  );

  // Maintainer plain comment ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "issue_comment",
      {
        action: "created",
        repository: { full_name: REPO },
        issue: { number: 12, state: "open" },
        comment: {
          user: { login: "JasirVoriya", type: "User" },
          body: "Thanks for reporting",
        },
      },
      opts,
    ),
    { action: "ignore", reason: "maintainer_comment_ignored" },
  );

  // Community comment on closed issue routes to triage
  const comm = classifyGitHubWebhook(
    "issue_comment",
    {
      action: "created",
      repository: { full_name: REPO },
      issue: { number: 34, state: "closed" },
      comment: {
        user: { login: "community-user", type: "User" },
        body: "Still reproduces on latest",
      },
    },
    opts,
  );
  assert.equal(comm.action, "dispatch");
  assert.equal(comm.role, "triage");
  assert.equal(comm.route, "issue_comment_triage");
  assert.equal(comm.issue_state, "closed");

  // External fork PR ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      {
        action: "opened",
        repository: { full_name: REPO },
        pull_request: {
          number: 55,
          head: { repo: { full_name: "fork/cozyting" }, sha: "abc", ref: "fix" },
          base: { repo: { full_name: REPO } },
        },
      },
      opts,
    ),
    { action: "ignore", reason: "external_fork_pr" },
  );

  // Same-repo PR (even opened by cozyting-developer[bot]) routes to reviewer
  const prAuto = classifyGitHubWebhook(
    "pull_request",
    {
      action: "opened",
      repository: { full_name: REPO },
      sender: { login: "cozyting-developer[bot]" },
      pull_request: {
        number: 56,
        head: { repo: { full_name: REPO }, sha: "def", ref: "fix/bug" },
        base: { repo: { full_name: REPO } },
      },
    },
    opts,
  );
  assert.equal(prAuto.action, "dispatch");
  assert.equal(prAuto.role, "reviewer");
  assert.equal(prAuto.route, "pr_auto_review");

  // Merged PR parses Fixes / Refs and ignores Related to
  const merged = classifyGitHubWebhook(
    "pull_request",
    {
      action: "closed",
      repository: { full_name: REPO },
      pull_request: {
        number: 88,
        merged: true,
        body: "Fix issue.\n\nFixes #10\nRefs #20\nRelated to #30\nFixes #10",
      },
    },
    opts,
  );
  assert.equal(merged.action, "dispatch");
  assert.equal(merged.role, "triage");
  assert.equal(merged.route, "pr_merged_writeback");
  assert.deepEqual(merged.refs_issues, [10, 20]);
});

test("handleGitHubWebhook verifies HMAC, deduplicates, forwards to right Orca URL, and hides secrets", async () => {
  const env = {
    GITHUB_REPO: REPO,
    GITHUB_WEBHOOK_SECRET: SECRET,
    ORCA_TRIAGE_WEBHOOK_URL: "https://hooks.orca.example/triage-secret",
    ORCA_DEVELOPER_WEBHOOK_URL: "https://hooks.orca.example/dev-secret",
    ORCA_REVIEWER_WEBHOOK_URL: "https://hooks.orca.example/rev-secret",
  };
  const cache = makeCache();
  const forwarded = [];
  const fetchImpl = async (url, init) => {
    forwarded.push({ url, body: JSON.parse(init.body) });
    return new Response("ok", { status: 200 });
  };

  // Invalid signature -> 401
  const badRes = await handleGitHubWebhook(
    makeRequest("issues", "del-0", { action: "opened", repository: { full_name: REPO }, issue: { number: 1 } }, "sha256=" + "0".repeat(64)),
    env,
    { fetchImpl, cache },
  );
  assert.equal(badRes.status, 401);
  assert.equal(forwarded.length, 0);

  // Bot-opened issue (cozyting-feedback[bot]) -> forwarded to triage
  const issuePayload = {
    action: "opened",
    repository: { full_name: REPO },
    sender: { login: "cozyting-feedback[bot]" },
    issue: { number: 77, state: "open", title: "[反馈/bug] test" },
  };
  const okRes = await handleGitHubWebhook(
    makeRequest("issues", "del-1", issuePayload),
    env,
    { fetchImpl, cache },
  );
  assert.equal(okRes.status, 202);
  const okJson = await okRes.json();
  assert.equal(okJson.status, "forwarded");
  assert.equal(okJson.role, "triage");
  assert.equal(forwarded.length, 1);
  assert.equal(forwarded[0].url, env.ORCA_TRIAGE_WEBHOOK_URL);
  assert.equal(forwarded[0].body.cozyting_route.subject_key, "issue-77");
  assert.equal(forwarded[0].body.untrusted_github_payload.issue.number, 77);
  assert.ok(!JSON.stringify(okJson).includes("triage-secret"));

  // Duplicate delivery -> 200 duplicate without re-forwarding
  const dupRes = await handleGitHubWebhook(
    makeRequest("issues", "del-1", issuePayload),
    env,
    { fetchImpl, cache },
  );
  assert.equal(dupRes.status, 200);
  assert.equal((await dupRes.json()).status, "duplicate");
  assert.equal(forwarded.length, 1);

  // Orca rejection -> 502 without leaking secret URL
  const failRes = await handleGitHubWebhook(
    makeRequest("issues", "del-2", issuePayload),
    env,
    {
      fetchImpl: async () => new Response("nope", { status: 500 }),
      cache,
    },
  );
  assert.equal(failRes.status, 502);
  const failText = await failRes.text();
  assert.ok(!failText.includes("triage-secret"));
});
