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

test("classifyGitHubWebhook routes release.published to ops and ignores non-published release actions", () => {
  const opts = { repo: REPO, allowedUsers: "JasirVoriya", enableIssueTriage: true };

  // release.published with release name
  const published = classifyGitHubWebhook(
    "release",
    {
      action: "published",
      repository: { full_name: REPO },
      sender: { login: "JasirVoriya" },
      release: {
        tag_name: "v1.2.0",
        name: "CozyTing v1.2.0",
        html_url: "https://github.com/JasirVoriya/cozyting/releases/tag/v1.2.0",
        draft: false,
      },
    },
    opts,
  );
  assert.equal(published.action, "dispatch");
  assert.equal(published.role, "ops");
  assert.equal(published.route, "release_published");
  assert.equal(published.subject_key, "release:v1.2.0");
  assert.equal(published.tag_name, "v1.2.0");
  assert.equal(published.title, "CozyTing v1.2.0");
  assert.equal(
    published.html_url,
    "https://github.com/JasirVoriya/cozyting/releases/tag/v1.2.0",
  );
  assert.equal(published.pr_number, null);
  assert.equal(published.issue_number, null);

  // release.published falls back to tag_name when release name is empty
  const noName = classifyGitHubWebhook(
    "release",
    {
      action: "published",
      repository: { full_name: REPO },
      release: {
        tag_name: "v1.2.1",
        name: "",
        html_url: "https://github.com/JasirVoriya/cozyting/releases/tag/v1.2.1",
      },
    },
    opts,
  );
  assert.equal(noName.action, "dispatch");
  assert.equal(noName.title, "v1.2.1");

  // release.created & release.edited ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "release",
      {
        action: "created",
        repository: { full_name: REPO },
        release: { tag_name: "v1.2.0" },
      },
      opts,
    ),
    { action: "ignore", reason: "release_action_created" },
  );
  assert.deepEqual(
    classifyGitHubWebhook(
      "release",
      {
        action: "edited",
        repository: { full_name: REPO },
        release: { tag_name: "v1.2.0" },
      },
      opts,
    ),
    { action: "ignore", reason: "release_action_edited" },
  );
});

test("classifyGitHubWebhook filters merged PR user-facing signals and fans out triage + ops", () => {
  const opts = { repo: REPO, allowedUsers: "JasirVoriya", enableIssueTriage: true };
  const sameRepoPr = (overrides) => ({
    action: "closed",
    repository: { full_name: REPO },
    sender: { login: "cozyting-reviewer[bot]" },
    pull_request: {
      number: 140,
      merged: true,
      title: "feat(android): add adaptive audio buffer",
      body: "Improves playback.\n\nFixes #42",
      html_url: "https://github.com/JasirVoriya/cozyting/pull/140",
      user: { login: "cozyting-developer[bot]" },
      labels: [],
      head: { repo: { full_name: REPO }, sha: "111", ref: "feat/audio-buffer" },
      base: { repo: { full_name: REPO } },
      ...overrides,
    },
  });

  // feat(android) + Fixes #42 -> fan-out BOTH triage and ops
  const both = classifyGitHubWebhook("pull_request", sameRepoPr({}), opts);
  assert.equal(both.action, "dispatch");
  assert.equal(both.dispatches.length, 2);
  assert.equal(both.dispatches[0].role, "triage");
  assert.equal(both.dispatches[0].route, "pr_merged_writeback");
  assert.deepEqual(both.dispatches[0].refs_issues, [42]);
  assert.equal(both.dispatches[1].role, "ops");
  assert.equal(both.dispatches[1].route, "pr_merged_update");
  assert.equal(both.dispatches[1].subject_key, "ops-pr:140");
  assert.equal(both.dispatches[1].pr_number, 140);
  assert.equal(both.dispatches[1].title, "feat(android): add adaptive audio buffer");

  // fix!: without Fixes #N -> ops only
  const fixOnly = classifyGitHubWebhook(
    "pull_request",
    sameRepoPr({
      number: 141,
      title: "FIX!: resolve crash on reconnect",
      body: "No linked issue",
    }),
    opts,
  );
  assert.equal(fixOnly.action, "dispatch");
  assert.equal(fixOnly.dispatches.length, 1);
  assert.equal(fixOnly.role, "ops");
  assert.equal(fixOnly.route, "pr_merged_update");
  assert.equal(fixOnly.subject_key, "ops-pr:141");

  // Non-conventional title with user-facing label -> ops
  const labeled = classifyGitHubWebhook(
    "pull_request",
    sameRepoPr({
      number: 142,
      title: "Improve speaker pairing screen",
      body: "",
      labels: [{ name: "enhancement" }],
    }),
    opts,
  );
  assert.equal(labeled.action, "dispatch");
  assert.equal(labeled.role, "ops");
  assert.equal(labeled.route, "pr_merged_update");

  // chore(ci): without announce/roadmap -> ignored for ops (even if carrying bug label)
  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      sameRepoPr({
        number: 143,
        title: "chore(ci): update workflow cache key",
        body: "",
        labels: [{ name: "bug" }],
      }),
      opts,
    ),
    { action: "ignore", reason: "no_refs_issues" },
  );

  // chore(ci): WITH Fixes #42 -> triage writeback only, no ops
  const choreWithFix = classifyGitHubWebhook(
    "pull_request",
    sameRepoPr({
      number: 144,
      title: "chore(ci): fix labeler permission",
      body: "Fixes #42",
    }),
    opts,
  );
  assert.equal(choreWithFix.action, "dispatch");
  assert.equal(choreWithFix.dispatches.length, 1);
  assert.equal(choreWithFix.role, "triage");
  assert.equal(choreWithFix.route, "pr_merged_writeback");

  // chore(ci): WITH announce label -> ops triggered
  const choreAnnounce = classifyGitHubWebhook(
    "pull_request",
    sameRepoPr({
      number: 145,
      title: "chore(ci): enable macOS DMG release pipeline",
      body: "",
      labels: [{ name: "announce" }],
    }),
    opts,
  );
  assert.equal(choreAnnounce.action, "dispatch");
  assert.equal(choreAnnounce.role, "ops");
  assert.equal(choreAnnounce.route, "pr_merged_update");

  // docs / test / refactor / style / Dependabot skipped unless announce or roadmap
  for (const title of [
    "docs: clarify README",
    "test(core): add fuzz test",
    "refactor(android): extract helper",
    "style: run rustfmt",
  ]) {
    assert.deepEqual(
      classifyGitHubWebhook(
        "pull_request",
        sameRepoPr({ title, body: "", labels: [] }),
        opts,
      ),
      { action: "ignore", reason: "no_refs_issues" },
    );
  }

  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      sameRepoPr({
        title: "fix(deps): bump tokio from 1.0 to 1.1",
        body: "",
        user: { login: "dependabot[bot]" },
        head: { repo: { full_name: REPO }, sha: "222", ref: "dependabot/cargo/tokio" },
      }),
      opts,
    ),
    { action: "ignore", reason: "no_refs_issues" },
  );

  // External fork merged PR does not trigger ops
  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      sameRepoPr({
        title: "feat(android): external contribution",
        body: "",
        head: { repo: { full_name: "fork/cozyting" }, sha: "333", ref: "feat/ext" },
      }),
      opts,
    ),
    { action: "ignore", reason: "external_fork_pr" },
  );
});

test("classifyGitHubWebhook enforces whitelist on @cozyting-ops comment and announce/roadmap labels", () => {
  const opts = { repo: REPO, allowedUsers: "JasirVoriya", enableIssueTriage: true };

  // Whitelisted @cozyting-ops on Issue
  const opsIssueComment = classifyGitHubWebhook(
    "issue_comment",
    {
      action: "created",
      repository: { full_name: REPO },
      issue: {
        number: 51,
        state: "open",
        title: "macOS roadmap",
        html_url: "https://github.com/JasirVoriya/cozyting/issues/51",
      },
      comment: {
        user: { login: "JasirVoriya", type: "User" },
        body: "@cozyting-ops 请整理一版社区更新公告",
        html_url: "https://github.com/JasirVoriya/cozyting/issues/51#issuecomment-1",
      },
    },
    opts,
  );
  assert.equal(opsIssueComment.action, "dispatch");
  assert.equal(opsIssueComment.role, "ops");
  assert.equal(opsIssueComment.route, "ops_manual_trigger");
  assert.equal(opsIssueComment.subject_key, "ops-issue:51");
  assert.equal(opsIssueComment.issue_number, 51);
  assert.equal(opsIssueComment.pr_number, null);
  assert.equal(opsIssueComment.title, "macOS roadmap");

  // Whitelisted @cozyting-ops on PR
  const opsPrComment = classifyGitHubWebhook(
    "issue_comment",
    {
      action: "created",
      repository: { full_name: REPO },
      issue: {
        number: 146,
        state: "closed",
        title: "feat(macos): menu bar audio switcher",
        html_url: "https://github.com/JasirVoriya/cozyting/pull/146",
        pull_request: { url: "https://api.github.com/repos/JasirVoriya/cozyting/pulls/146" },
      },
      comment: {
        user: { login: "JasirVoriya", type: "User" },
        body: "@cozyting-ops draft release notes",
      },
    },
    opts,
  );
  assert.equal(opsPrComment.action, "dispatch");
  assert.equal(opsPrComment.role, "ops");
  assert.equal(opsPrComment.route, "ops_manual_trigger");
  assert.equal(opsPrComment.subject_key, "ops-pr:146");
  assert.equal(opsPrComment.pr_number, 146);
  assert.equal(opsPrComment.issue_number, null);

  // Non-whitelisted @cozyting-ops comment ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "issue_comment",
      {
        action: "created",
        repository: { full_name: REPO },
        issue: { number: 51, state: "open" },
        comment: {
          user: { login: "stranger", type: "User" },
          body: "@cozyting-ops announce this",
        },
      },
      opts,
    ),
    { action: "ignore", reason: "sender_not_whitelisted" },
  );

  // Maintainer adds roadmap label on Issue -> ops_manual_trigger
  const issueLabeled = classifyGitHubWebhook(
    "issues",
    {
      action: "labeled",
      repository: { full_name: REPO },
      sender: { login: "JasirVoriya" },
      label: { name: "roadmap" },
      issue: {
        number: 60,
        state: "open",
        title: "iOS client plan",
        html_url: "https://github.com/JasirVoriya/cozyting/issues/60",
      },
    },
    opts,
  );
  assert.equal(issueLabeled.action, "dispatch");
  assert.equal(issueLabeled.role, "ops");
  assert.equal(issueLabeled.route, "ops_manual_trigger");
  assert.equal(issueLabeled.subject_key, "ops-issue:60");
  assert.equal(issueLabeled.issue_number, 60);

  // Maintainer adds announce label on PR -> ops_manual_trigger
  const prLabeled = classifyGitHubWebhook(
    "pull_request",
    {
      action: "labeled",
      repository: { full_name: REPO },
      sender: { login: "JasirVoriya" },
      label: { name: "announce" },
      pull_request: {
        number: 150,
        title: "feat(android): low-latency mode",
        html_url: "https://github.com/JasirVoriya/cozyting/pull/150",
      },
    },
    opts,
  );
  assert.equal(prLabeled.action, "dispatch");
  assert.equal(prLabeled.role, "ops");
  assert.equal(prLabeled.route, "ops_manual_trigger");
  assert.equal(prLabeled.subject_key, "ops-pr:150");
  assert.equal(prLabeled.pr_number, 150);

  // Non-whitelisted sender adding announce label -> ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "issues",
      {
        action: "labeled",
        repository: { full_name: REPO },
        sender: { login: "cozyting-triage[bot]" },
        label: { name: "announce" },
        issue: { number: 60, state: "open" },
      },
      opts,
    ),
    { action: "ignore", reason: "sender_not_whitelisted" },
  );

  // Unrelated label -> ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      {
        action: "labeled",
        repository: { full_name: REPO },
        sender: { login: "JasirVoriya" },
        label: { name: "android" },
        pull_request: { number: 150 },
      },
      opts,
    ),
    { action: "ignore", reason: "pr_label_ignored" },
  );
});

test("handleGitHubWebhook fans out triage + ops, forwards release_published, and gracefully skips when ORCA_OPS_WEBHOOK_URL is unset", async () => {
  const baseEnv = {
    GITHUB_REPO: REPO,
    GITHUB_WEBHOOK_SECRET: SECRET,
    ORCA_TRIAGE_WEBHOOK_URL: "https://hooks.orca.example/triage-secret",
    ORCA_DEVELOPER_WEBHOOK_URL: "https://hooks.orca.example/dev-secret",
    ORCA_REVIEWER_WEBHOOK_URL: "https://hooks.orca.example/rev-secret",
    ORCA_OPS_WEBHOOK_URL: "https://hooks.orca.example/ops-secret",
  };
  const cache = makeCache();
  const forwarded = [];
  const fetchImpl = async (url, init) => {
    forwarded.push({ url, body: JSON.parse(init.body) });
    return new Response("ok", { status: 200 });
  };

  // 1. release.published -> forwarded to ORCA_OPS_WEBHOOK_URL
  const relPayload = {
    action: "published",
    repository: { full_name: REPO },
    sender: { login: "JasirVoriya" },
    release: {
      tag_name: "v1.3.0",
      name: "CozyTing v1.3.0",
      html_url: "https://github.com/JasirVoriya/cozyting/releases/tag/v1.3.0",
    },
  };
  const relRes = await handleGitHubWebhook(
    makeRequest("release", "ops-del-1", relPayload),
    baseEnv,
    { fetchImpl, cache },
  );
  assert.equal(relRes.status, 202);
  const relJson = await relRes.json();
  assert.equal(relJson.status, "forwarded");
  assert.equal(relJson.role, "ops");
  assert.equal(relJson.route, "release_published");
  assert.equal(forwarded.length, 1);
  assert.equal(forwarded[0].url, baseEnv.ORCA_OPS_WEBHOOK_URL);
  assert.deepEqual(
    {
      route: forwarded[0].body.cozyting_route.route,
      delivery_id: forwarded[0].body.cozyting_route.delivery_id,
      subject_key: forwarded[0].body.cozyting_route.subject_key,
      tag_name: forwarded[0].body.cozyting_route.tag_name,
      pr_number: forwarded[0].body.cozyting_route.pr_number,
      issue_number: forwarded[0].body.cozyting_route.issue_number,
      title: forwarded[0].body.cozyting_route.title,
      html_url: forwarded[0].body.cozyting_route.html_url,
    },
    {
      route: "release_published",
      delivery_id: "ops-del-1",
      subject_key: "release:v1.3.0",
      tag_name: "v1.3.0",
      pr_number: null,
      issue_number: null,
      title: "CozyTing v1.3.0",
      html_url: "https://github.com/JasirVoriya/cozyting/releases/tag/v1.3.0",
    },
  );
  assert.equal(forwarded[0].body.untrusted_github_payload.release.tag_name, "v1.3.0");
  assert.ok(!JSON.stringify(relJson).includes("ops-secret"));

  // 2. Merged feat PR with Fixes #42 -> fans out to BOTH triage AND ops
  const mergedPayload = {
    action: "closed",
    repository: { full_name: REPO },
    sender: { login: "cozyting-reviewer[bot]" },
    pull_request: {
      number: 200,
      merged: true,
      title: "feat(android): support quick volume preset",
      body: "Added quick preset.\n\nFixes #42",
      html_url: "https://github.com/JasirVoriya/cozyting/pull/200",
      user: { login: "cozyting-developer[bot]" },
      labels: [],
      head: { repo: { full_name: REPO }, sha: "abc", ref: "feat/volume-preset" },
      base: { repo: { full_name: REPO } },
    },
  };
  const fanoutRes = await handleGitHubWebhook(
    makeRequest("pull_request", "ops-del-2", mergedPayload),
    baseEnv,
    { fetchImpl, cache },
  );
  assert.equal(fanoutRes.status, 202);
  const fanoutJson = await fanoutRes.json();
  assert.equal(fanoutJson.status, "forwarded");
  assert.equal(fanoutJson.forwarded.length, 2);
  assert.equal(forwarded.length, 3);
  assert.equal(forwarded[1].url, baseEnv.ORCA_TRIAGE_WEBHOOK_URL);
  assert.equal(forwarded[1].body.cozyting_route.route, "pr_merged_writeback");
  assert.deepEqual(forwarded[1].body.cozyting_route.refs_issues, [42]);
  assert.equal(forwarded[2].url, baseEnv.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[2].body.cozyting_route.route, "pr_merged_update");
  assert.equal(forwarded[2].body.cozyting_route.subject_key, "ops-pr:200");
  assert.equal(forwarded[2].body.cozyting_route.pr_number, 200);
  assert.equal(
    forwarded[2].body.cozyting_route.title,
    "feat(android): support quick volume preset",
  );
  assert.equal(
    forwarded[2].body.cozyting_route.html_url,
    "https://github.com/JasirVoriya/cozyting/pull/200",
  );

  // 3. ORCA_OPS_WEBHOOK_URL unset: ops-only release event gracefully skipped (200)
  const envWithoutOps = {
    ...baseEnv,
    ORCA_OPS_WEBHOOK_URL: "",
  };
  const skipOnlyRes = await handleGitHubWebhook(
    makeRequest("release", "ops-del-3", relPayload),
    envWithoutOps,
    { fetchImpl, cache },
  );
  assert.equal(skipOnlyRes.status, 200);
  const skipOnlyJson = await skipOnlyRes.json();
  assert.equal(skipOnlyJson.status, "skipped");
  assert.equal(skipOnlyJson.reason, "ops_webhook_not_configured");
  assert.equal(forwarded.length, 3);

  // 4. ORCA_OPS_WEBHOOK_URL unset: fan-out PR still forwards triage without error
  const skipFanoutRes = await handleGitHubWebhook(
    makeRequest("pull_request", "ops-del-4", mergedPayload),
    envWithoutOps,
    { fetchImpl, cache },
  );
  assert.equal(skipFanoutRes.status, 202);
  const skipFanoutJson = await skipFanoutRes.json();
  assert.equal(skipFanoutJson.status, "forwarded");
  assert.equal(skipFanoutJson.role, "triage");
  assert.equal(skipFanoutJson.forwarded.length, 1);
  assert.equal(skipFanoutJson.skipped.length, 1);
  assert.equal(skipFanoutJson.skipped[0].role, "ops");
  assert.equal(forwarded.length, 4);
  assert.equal(forwarded[3].url, baseEnv.ORCA_TRIAGE_WEBHOOK_URL);
  assert.equal(forwarded[3].body.cozyting_route.route, "pr_merged_writeback");

  // 5. Ops endpoint failure during fan-out never breaks triage writeback or leaks URL
  const partialRes = await handleGitHubWebhook(
    makeRequest("pull_request", "ops-del-5", mergedPayload),
    baseEnv,
    {
      fetchImpl: async (url) => {
        if (url === baseEnv.ORCA_OPS_WEBHOOK_URL) {
          return new Response("ops down", { status: 500 });
        }
        return new Response("ok", { status: 200 });
      },
      cache,
    },
  );
  assert.equal(partialRes.status, 202);
  const partialText = await partialRes.text();
  assert.ok(!partialText.includes("ops-secret"));
  const partialJson = JSON.parse(partialText);
  assert.equal(partialJson.forwarded.length, 1);
  assert.equal(partialJson.forwarded[0].role, "triage");
  assert.equal(partialJson.failed.length, 1);
  assert.equal(partialJson.failed[0].role, "ops");

  // 6. Duplicate delivery of fan-out PR does not re-forward to triage or ops
  const dupFanoutRes = await handleGitHubWebhook(
    makeRequest("pull_request", "ops-del-2", mergedPayload),
    baseEnv,
    { fetchImpl, cache },
  );
  assert.equal(dupFanoutRes.status, 200);
  assert.equal((await dupFanoutRes.json()).status, "duplicate");
  assert.equal(forwarded.length, 4);

  // 7. Whitelisted @cozyting-ops manual trigger forwards full cozyting_route envelope
  const manualPayload = {
    action: "created",
    repository: { full_name: REPO },
    issue: {
      number: 88,
      state: "open",
      title: "Q3 release roadmap",
      html_url: "https://github.com/JasirVoriya/cozyting/issues/88",
    },
    comment: {
      user: { login: "JasirVoriya", type: "User" },
      body: "@cozyting-ops summarize highlights",
    },
  };
  const manualRes = await handleGitHubWebhook(
    makeRequest("issue_comment", "ops-del-6", manualPayload),
    baseEnv,
    { fetchImpl, cache },
  );
  assert.equal(manualRes.status, 202);
  assert.equal(forwarded.length, 5);
  assert.equal(forwarded[4].url, baseEnv.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[4].body.cozyting_route.route, "ops_manual_trigger");
  assert.equal(forwarded[4].body.cozyting_route.subject_key, "ops-issue:88");
  assert.equal(forwarded[4].body.cozyting_route.issue_number, 88);
  assert.equal(forwarded[4].body.cozyting_route.pr_number, null);
  assert.equal(forwarded[4].body.cozyting_route.tag_name, null);
  assert.equal(forwarded[4].body.cozyting_route.title, "Q3 release roadmap");
  assert.equal(
    forwarded[4].body.cozyting_route.html_url,
    "https://github.com/JasirVoriya/cozyting/issues/88",
  );
  assert.equal(forwarded[4].body.untrusted_github_payload.issue.number, 88);
});
