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

test("classifyGitHubWebhook routes merged PR pr_merged_update only on explicit announce label, emits qq_dev_brief S4 for user-facing merges, and preserves triage fan-out", () => {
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

  // announce label + Fixes #42 -> fan-out triage + ops(pr_merged_update) + ops(qq_dev_brief)
  const both = classifyGitHubWebhook(
    "pull_request",
    sameRepoPr({ labels: [{ name: "announce" }] }),
    opts,
  );
  assert.equal(both.action, "dispatch");
  assert.equal(both.dispatches.length, 3);
  assert.equal(both.dispatches[0].role, "triage");
  assert.equal(both.dispatches[0].route, "pr_merged_writeback");
  assert.deepEqual(both.dispatches[0].refs_issues, [42]);
  assert.equal(both.dispatches[1].role, "ops");
  assert.equal(both.dispatches[1].route, "pr_merged_update");
  assert.equal(both.dispatches[1].subject_key, "ops-pr:140");
  assert.equal(both.dispatches[1].pr_number, 140);
  assert.equal(both.dispatches[1].title, "feat(android): add adaptive audio buffer");
  assert.equal(both.dispatches[2].role, "ops");
  assert.equal(both.dispatches[2].route, "qq_dev_brief");
  assert.equal(both.dispatches[2].brief_stage, "pr_merged");
  assert.equal(both.dispatches[2].event_key, "pr:140:merged");
  assert.equal(both.dispatches[2].subject_key, "qq-brief-pr:140:merged");
  assert.deepEqual(both.dispatches[2].refs_issues, [42]);

  // announce label without Fixes #N (even chore(ci) title) -> ops pr_merged_update + qq_dev_brief
  const announceOnly = classifyGitHubWebhook(
    "pull_request",
    sameRepoPr({
      number: 141,
      title: "chore(ci): enable macOS DMG release pipeline",
      body: "No linked issue",
      labels: [{ name: "announce" }],
    }),
    opts,
  );
  assert.equal(announceOnly.action, "dispatch");
  assert.equal(announceOnly.dispatches.length, 2);
  assert.equal(announceOnly.role, "ops");
  assert.equal(announceOnly.route, "pr_merged_update");
  assert.equal(announceOnly.subject_key, "ops-pr:141");
  assert.equal(announceOnly.dispatches[1].role, "ops");
  assert.equal(announceOnly.dispatches[1].route, "qq_dev_brief");
  assert.equal(announceOnly.dispatches[1].brief_stage, "pr_merged");
  assert.equal(announceOnly.dispatches[1].event_key, "pr:141:merged");

  // Plain feat/fix PR with Fixes #42 (no announce label) -> triage writeback + qq_dev_brief, NO pr_merged_update
  const plainFeatWithFix = classifyGitHubWebhook(
    "pull_request",
    sameRepoPr({
      number: 142,
      title: "feat(android): add adaptive audio buffer",
      body: "Fixes #42",
      labels: [{ name: "enhancement" }],
    }),
    opts,
  );
  assert.equal(plainFeatWithFix.action, "dispatch");
  assert.equal(plainFeatWithFix.dispatches.length, 2);
  assert.equal(plainFeatWithFix.dispatches[0].role, "triage");
  assert.equal(plainFeatWithFix.dispatches[0].route, "pr_merged_writeback");
  assert.equal(plainFeatWithFix.dispatches[1].role, "ops");
  assert.equal(plainFeatWithFix.dispatches[1].route, "qq_dev_brief");
  assert.equal(plainFeatWithFix.dispatches[1].brief_stage, "pr_merged");
  assert.equal(plainFeatWithFix.dispatches[1].event_key, "pr:142:merged");

  // User-facing merged PRs without announce emit qq_dev_brief (NOT pr_merged_update)
  for (const overrides of [
    { number: 143, title: "feat(android): routine feature", body: "", labels: [] },
    { number: 144, title: "FIX!: routine bug fix", body: "", labels: [{ name: "bug" }] },
    { number: 145, title: "Improve speaker pairing", body: "", labels: [{ name: "enhancement" }] },
  ]) {
    const res = classifyGitHubWebhook("pull_request", sameRepoPr(overrides), opts);
    assert.equal(res.action, "dispatch");
    assert.equal(res.dispatches.length, 1);
    assert.equal(res.role, "ops");
    assert.equal(res.route, "qq_dev_brief");
    assert.equal(res.brief_stage, "pr_merged");
    assert.equal(res.event_key, `pr:${overrides.number}:merged`);
  }

  // Non-user / roadmap-only / chore / docs / ci / Dependabot merged PRs without announce -> ignored
  for (const overrides of [
    { title: "Major milestone", body: "", labels: [{ name: "roadmap" }] },
    { title: "chore(ci): update workflow cache key", body: "", labels: [] },
    { title: "ci(macos): narrow path filter", body: "", labels: [{ name: "ci" }] },
    { title: "docs(compatibility): record speaker findings", body: "", labels: [{ name: "documentation" }] },
    { title: "refactor(core): tidy internal helper", body: "", labels: [] },
    {
      title: "fix(deps): bump tokio from 1.0 to 1.1",
      body: "",
      user: { login: "dependabot[bot]" },
      head: { repo: { full_name: REPO }, sha: "222", ref: "dependabot/cargo/tokio" },
    },
  ]) {
    assert.deepEqual(
      classifyGitHubWebhook("pull_request", sameRepoPr(overrides), opts),
      { action: "ignore", reason: "no_refs_issues" },
    );
  }

  // External fork merged PR even with announce label does not trigger ops
  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      sameRepoPr({
        title: "feat(android): external contribution",
        body: "",
        labels: [{ name: "announce" }],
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

  // Maintainer adds announce label on OPEN (unmerged) PR -> deferred until merge to avoid duplicate wakes
  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      {
        action: "labeled",
        repository: { full_name: REPO },
        sender: { login: "JasirVoriya" },
        label: { name: "announce" },
        pull_request: {
          number: 150,
          state: "open",
          merged: false,
          title: "feat(android): low-latency mode",
          html_url: "https://github.com/JasirVoriya/cozyting/pull/150",
        },
      },
      opts,
    ),
    { action: "ignore", reason: "pr_announce_waits_for_merge" },
  );

  // Maintainer adds announce label on ALREADY-MERGED PR -> ops_manual_trigger
  const prLabeledMerged = classifyGitHubWebhook(
    "pull_request",
    {
      action: "labeled",
      repository: { full_name: REPO },
      sender: { login: "JasirVoriya" },
      label: { name: "announce" },
      pull_request: {
        number: 150,
        state: "closed",
        merged: true,
        title: "feat(android): low-latency mode",
        html_url: "https://github.com/JasirVoriya/cozyting/pull/150",
      },
    },
    opts,
  );
  assert.equal(prLabeledMerged.action, "dispatch");
  assert.equal(prLabeledMerged.role, "ops");
  assert.equal(prLabeledMerged.route, "ops_manual_trigger");
  assert.equal(prLabeledMerged.subject_key, "ops-pr:150");
  assert.equal(prLabeledMerged.pr_number, 150);

  // Maintainer adds roadmap label on OPEN PR -> ops_manual_trigger immediately (and won't re-fire on merge)
  const prLabeledRoadmap = classifyGitHubWebhook(
    "pull_request",
    {
      action: "labeled",
      repository: { full_name: REPO },
      sender: { login: "JasirVoriya" },
      label: { name: "roadmap" },
      pull_request: {
        number: 151,
        state: "open",
        merged: false,
        title: "feat(macos): initial client milestone",
        html_url: "https://github.com/JasirVoriya/cozyting/pull/151",
      },
    },
    opts,
  );
  assert.equal(prLabeledRoadmap.action, "dispatch");
  assert.equal(prLabeledRoadmap.role, "ops");
  assert.equal(prLabeledRoadmap.route, "ops_manual_trigger");
  assert.equal(prLabeledRoadmap.subject_key, "ops-pr:151");
  assert.equal(prLabeledRoadmap.pr_number, 151);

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

  // 2. Merged PR with explicit `announce` label + Fixes #42 -> fans out to triage + ops(pr_merged_update) + ops(qq_dev_brief)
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
      labels: [{ name: "announce" }],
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
  assert.equal(fanoutJson.forwarded.length, 3);
  assert.equal(forwarded.length, 4);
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
  assert.equal(forwarded[3].url, baseEnv.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[3].body.cozyting_route.route, "qq_dev_brief");
  assert.equal(forwarded[3].body.cozyting_route.brief_stage, "pr_merged");
  assert.equal(forwarded[3].body.cozyting_route.event_key, "pr:200:merged");
  assert.equal(forwarded[3].body.cozyting_route.subject_key, "qq-brief-pr:200:merged");

  // 2b. Routine merged feat PR without `announce` label + Fixes #42 -> triage + qq_dev_brief (NO pr_merged_update)
  const routineMergedPayload = {
    ...mergedPayload,
    pull_request: {
      ...mergedPayload.pull_request,
      number: 201,
      labels: [{ name: "enhancement" }],
    },
  };
  const routineRes = await handleGitHubWebhook(
    makeRequest("pull_request", "ops-del-2b", routineMergedPayload),
    baseEnv,
    { fetchImpl, cache },
  );
  assert.equal(routineRes.status, 202);
  const routineJson = await routineRes.json();
  assert.equal(routineJson.forwarded.length, 2);
  assert.equal(routineJson.forwarded[0].role, "triage");
  assert.equal(routineJson.forwarded[0].route, "pr_merged_writeback");
  assert.equal(routineJson.forwarded[1].role, "ops");
  assert.equal(routineJson.forwarded[1].route, "qq_dev_brief");
  assert.equal(routineJson.forwarded[1].brief_stage, "pr_merged");
  assert.equal(routineJson.forwarded[1].event_key, "pr:201:merged");
  assert.equal(forwarded.length, 6);
  assert.equal(forwarded[4].url, baseEnv.ORCA_TRIAGE_WEBHOOK_URL);
  assert.equal(forwarded[5].url, baseEnv.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[5].body.cozyting_route.route, "qq_dev_brief");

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
  assert.equal(forwarded.length, 6);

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
  assert.equal(skipFanoutJson.skipped.length, 2);
  assert.equal(skipFanoutJson.skipped[0].role, "ops");
  assert.equal(skipFanoutJson.skipped[1].role, "ops");
  assert.equal(forwarded.length, 7);
  assert.equal(forwarded[6].url, baseEnv.ORCA_TRIAGE_WEBHOOK_URL);
  assert.equal(forwarded[6].body.cozyting_route.route, "pr_merged_writeback");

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
  assert.equal(partialJson.failed.length, 2);
  assert.equal(partialJson.failed[0].role, "ops");
  assert.equal(partialJson.failed[1].role, "ops");

  // 6. Duplicate delivery of fan-out PR does not re-forward to triage or ops
  const dupFanoutRes = await handleGitHubWebhook(
    makeRequest("pull_request", "ops-del-2", mergedPayload),
    baseEnv,
    { fetchImpl, cache },
  );
  assert.equal(dupFanoutRes.status, 200);
  assert.equal((await dupFanoutRes.json()).status, "duplicate");
  assert.equal(forwarded.length, 7);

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
  assert.equal(forwarded.length, 8);
  assert.equal(forwarded[7].url, baseEnv.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[7].body.cozyting_route.route, "ops_manual_trigger");
  assert.equal(forwarded[7].body.cozyting_route.subject_key, "ops-issue:88");
  assert.equal(forwarded[7].body.cozyting_route.issue_number, 88);
  assert.equal(forwarded[7].body.cozyting_route.pr_number, null);
  assert.equal(forwarded[7].body.cozyting_route.tag_name, null);
  assert.equal(forwarded[7].body.cozyting_route.title, "Q3 release roadmap");
  assert.equal(
    forwarded[7].body.cozyting_route.html_url,
    "https://github.com/JasirVoriya/cozyting/issues/88",
  );
  assert.equal(forwarded[7].body.untrusted_github_payload.issue.number, 88);
});

test("classifyGitHubWebhook routes Stage S2 issues.labeled confirmed to qq_dev_brief with strict allowlist and noise guards", () => {
  const opts = { repo: REPO, allowedUsers: "JasirVoriya", enableIssueTriage: true };
  const makeLabeledIssue = (overrides = {}) => ({
    action: "labeled",
    repository: { full_name: REPO },
    sender: { login: "cozyting-triage[bot]" },
    label: { name: "confirmed" },
    issue: {
      number: 155,
      state: "open",
      title: "[反馈/bug] 小米音箱播放 5 分钟后静音",
      html_url: "https://github.com/JasirVoriya/cozyting/issues/155",
      labels: [{ name: "bug" }, { name: "android" }, { name: "confirmed" }],
    },
    ...overrides,
  });

  // 1. Confirmed by cozyting-triage[bot] -> qq_dev_brief S2
  const byTriage = classifyGitHubWebhook("issues", makeLabeledIssue(), opts);
  assert.equal(byTriage.action, "dispatch");
  assert.equal(byTriage.dispatches.length, 1);
  assert.equal(byTriage.role, "ops");
  assert.equal(byTriage.route, "qq_dev_brief");
  assert.equal(byTriage.brief_stage, "confirmed");
  assert.equal(byTriage.event_key, "issue:155:confirmed");
  assert.equal(byTriage.subject_key, "qq-brief-issue:155:confirmed");
  assert.equal(byTriage.number, 155);
  assert.equal(byTriage.issue_number, 155);
  assert.equal(byTriage.pr_number, null);
  assert.equal(byTriage.is_pr, false);
  assert.equal(byTriage.sender, "cozyting-triage[bot]");
  assert.deepEqual(byTriage.refs_issues, [155]);

  // 2. Confirmed by maintainer (allowedUsers) -> qq_dev_brief S2 (case-insensitive label name)
  const byMaintainer = classifyGitHubWebhook(
    "issues",
    makeLabeledIssue({
      sender: { login: "JasirVoriya" },
      label: { name: "Confirmed" },
    }),
    opts,
  );
  assert.equal(byMaintainer.action, "dispatch");
  assert.equal(byMaintainer.role, "ops");
  assert.equal(byMaintainer.route, "qq_dev_brief");
  assert.equal(byMaintainer.brief_stage, "confirmed");
  assert.equal(byMaintainer.event_key, "issue:155:confirmed");

  // 3. Confirmed by untrusted external user -> rejected
  assert.deepEqual(
    classifyGitHubWebhook(
      "issues",
      makeLabeledIssue({ sender: { login: "external-user" } }),
      opts,
    ),
    { action: "ignore", reason: "sender_not_whitelisted" },
  );

  // 4. Issue carrying any noise label -> rejected
  for (const noiseLabel of [
    "duplicate",
    "invalid",
    "wontfix",
    "question",
    "ci",
    "chore",
    "documentation",
    "automation",
    "dependencies",
  ]) {
    assert.deepEqual(
      classifyGitHubWebhook(
        "issues",
        makeLabeledIssue({
          issue: {
            number: 155,
            state: "open",
            title: "noise case",
            labels: [{ name: "confirmed" }, { name: noiseLabel }],
          },
        }),
        opts,
      ),
      { action: "ignore", reason: "issue_noise_label_excluded" },
    );
  }

  // 5. Closed issue -> rejected
  assert.deepEqual(
    classifyGitHubWebhook(
      "issues",
      makeLabeledIssue({
        issue: {
          number: 155,
          state: "closed",
          state_reason: "not_planned",
          title: "closed issue",
          labels: [{ name: "confirmed" }],
        },
      }),
      opts,
    ),
    { action: "ignore", reason: "issue_not_open" },
  );

  // 6. PR-backed issue payload -> rejected
  assert.deepEqual(
    classifyGitHubWebhook(
      "issues",
      makeLabeledIssue({
        issue: {
          number: 155,
          state: "open",
          pull_request: { url: "https://api.github.com/repos/JasirVoriya/cozyting/pulls/155" },
          labels: [{ name: "confirmed" }],
        },
      }),
      opts,
    ),
    { action: "ignore", reason: "issue_is_pull_request" },
  );

  // 7. Non-confirmed label -> ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "issues",
      makeLabeledIssue({ label: { name: "bug" } }),
      opts,
    ),
    { action: "ignore", reason: "issue_label_ignored" },
  );

  // 8. Raw S1 issues.opened NEVER emits qq_dev_brief (triage only)
  const rawOpened = classifyGitHubWebhook(
    "issues",
    {
      action: "opened",
      repository: { full_name: REPO },
      sender: { login: "cozyting-feedback[bot]" },
      issue: {
        number: 156,
        state: "open",
        title: "[反馈/bug] raw report",
        labels: [{ name: "bug" }],
      },
    },
    opts,
  );
  assert.equal(rawOpened.action, "dispatch");
  assert.equal(rawOpened.dispatches.length, 1);
  assert.equal(rawOpened.role, "triage");
  assert.equal(rawOpened.route, "issue_triage");
});

test("classifyGitHubWebhook routes Stage S3 pull_request opened / ready_for_review to qq_dev_brief and filters internal PRs", () => {
  const opts = { repo: REPO, allowedUsers: "JasirVoriya", enableIssueTriage: true };
  const makePr = (action, overrides = {}, sender = "cozyting-developer[bot]") => ({
    action,
    repository: { full_name: REPO },
    sender: { login: sender },
    pull_request: {
      number: 160,
      draft: false,
      title: "fix(core): stabilize reconnect state machine",
      body: "Addresses timeout.\n\nRefs #155",
      html_url: "https://github.com/JasirVoriya/cozyting/pull/160",
      user: { login: "cozyting-developer[bot]" },
      labels: [],
      head: { repo: { full_name: REPO }, sha: "abc123", ref: "fix/issue-155" },
      base: { repo: { full_name: REPO } },
      ...overrides,
    },
  });

  // 1. User-facing fix(core): with Refs #155 -> fans out to reviewer + ops/qq_dev_brief (issue:155:pr_opened)
  const withIssue = classifyGitHubWebhook("pull_request", makePr("opened"), opts);
  assert.equal(withIssue.action, "dispatch");
  assert.equal(withIssue.dispatches.length, 2);
  assert.equal(withIssue.dispatches[0].role, "reviewer");
  assert.equal(withIssue.dispatches[0].route, "pr_auto_review");
  assert.equal(withIssue.dispatches[1].role, "ops");
  assert.equal(withIssue.dispatches[1].route, "qq_dev_brief");
  assert.equal(withIssue.dispatches[1].brief_stage, "pr_opened");
  assert.equal(withIssue.dispatches[1].event_key, "issue:155:pr_opened");
  assert.equal(withIssue.dispatches[1].subject_key, "qq-brief-issue:155:pr_opened");
  assert.equal(withIssue.dispatches[1].pr_number, 160);
  assert.deepEqual(withIssue.dispatches[1].refs_issues, [155]);

  // 2. Linked via Related to #106 -> issue:106:pr_opened
  const relatedPr = classifyGitHubWebhook(
    "pull_request",
    makePr("opened", {
      number: 161,
      title: "Improve reconnect Wi-Fi lock handling",
      body: "Related to #106",
    }),
    opts,
  );
  assert.equal(relatedPr.dispatches.length, 2);
  assert.equal(relatedPr.dispatches[1].route, "qq_dev_brief");
  assert.equal(relatedPr.dispatches[1].event_key, "issue:106:pr_opened");
  assert.deepEqual(relatedPr.dispatches[1].refs_issues, [106]);

  // 3. feat(android): without linked issue -> pr:162:opened
  const featNoIssue = classifyGitHubWebhook(
    "pull_request",
    makePr("opened", {
      number: 162,
      title: "feat(android): add sleep timer",
      body: "Adds optional sleep timer.",
    }),
    opts,
  );
  assert.equal(featNoIssue.dispatches.length, 2);
  assert.equal(featNoIssue.dispatches[1].route, "qq_dev_brief");
  assert.equal(featNoIssue.dispatches[1].event_key, "pr:162:opened");
  assert.equal(featNoIssue.dispatches[1].subject_key, "qq-brief-pr:162:opened");
  assert.deepEqual(featNoIssue.dispatches[1].refs_issues, []);

  // 4. ready_for_review on user-facing PR -> ops/qq_dev_brief only
  const ready = classifyGitHubWebhook(
    "pull_request",
    makePr("ready_for_review", { number: 163, draft: false }),
    opts,
  );
  assert.equal(ready.action, "dispatch");
  assert.equal(ready.dispatches.length, 1);
  assert.equal(ready.role, "ops");
  assert.equal(ready.route, "qq_dev_brief");
  assert.equal(ready.brief_stage, "pr_opened");
  assert.equal(ready.event_key, "issue:155:pr_opened");

  // 5. ready_for_review on noise PR -> ignored
  assert.deepEqual(
    classifyGitHubWebhook(
      "pull_request",
      makePr("ready_for_review", { title: "chore(release): prepare v0.9.16", body: "" }),
      opts,
    ),
    { action: "ignore", reason: "pr_brief_filtered" },
  );

  // 6. Noise prefixes, noise labels, draft PR, Dependabot -> reviewer ONLY, NO ops
  const nonBriefCases = [
    { title: "chore(release): prepare v0.9.16", body: "Fixes #155" },
    { title: "ci(macos): narrow trigger", body: "Fixes #155" },
    { title: "docs(compatibility): add speaker matrix", body: "Fixes #81", labels: [{ name: "compatibility" }] },
    { title: "test(core): add pacer fixtures", body: "Refs #152" },
    { title: "build(android): tune gradle flags", body: "" },
    { title: "style: format rust files", body: "" },
    { title: "refactor(core): split helper", body: "Refs #155" },
    { title: "fix(core): internal change", body: "Refs #155", labels: [{ name: "ci" }] },
    { title: "feat(docs): update guide", body: "", labels: [{ name: "documentation" }] },
    { title: "fix(core): work in progress", body: "Refs #155", draft: true },
    {
      title: "fix(deps): bump serde",
      body: "",
      user: { login: "dependabot[bot]" },
      labels: [{ name: "dependencies" }],
    },
  ];
  for (const overrides of nonBriefCases) {
    const res = classifyGitHubWebhook("pull_request", makePr("opened", overrides), opts);
    assert.equal(res.action, "dispatch");
    assert.equal(res.dispatches.length, 1);
    assert.equal(res.role, "reviewer");
    assert.equal(res.route, "pr_auto_review");
  }

  // 7. synchronize / reopened do NOT trigger qq_dev_brief S3 (reviewer only)
  for (const action of ["synchronize", "reopened"]) {
    const res = classifyGitHubWebhook("pull_request", makePr(action), opts);
    assert.equal(res.action, "dispatch");
    assert.equal(res.dispatches.length, 1);
    assert.equal(res.role, "reviewer");
    assert.equal(res.route, "pr_auto_review");
  }
});

test("classifyGitHubWebhook routes Stage S4 merged PRs with Related to and Refs accurately", () => {
  const opts = { repo: REPO, allowedUsers: "JasirVoriya", enableIssueTriage: true };
  const makeMergedPr = (overrides = {}) => ({
    action: "closed",
    repository: { full_name: REPO },
    sender: { login: "cozyting-reviewer[bot]" },
    pull_request: {
      number: 170,
      merged: true,
      title: "fix(android): acquire Wi-Fi lock during reconnect",
      body: "Related to #106",
      html_url: "https://github.com/JasirVoriya/cozyting/pull/170",
      user: { login: "cozyting-developer[bot]" },
      labels: [],
      head: { repo: { full_name: REPO }, sha: "aaa", ref: "fix/issue-106" },
      base: { repo: { full_name: REPO } },
      ...overrides,
    },
  });

  // 1. fix(android): with Related to #106 -> ops/qq_dev_brief only (triage writeback ignores Related to)
  const relatedMerged = classifyGitHubWebhook("pull_request", makeMergedPr(), opts);
  assert.equal(relatedMerged.action, "dispatch");
  assert.equal(relatedMerged.dispatches.length, 1);
  assert.equal(relatedMerged.role, "ops");
  assert.equal(relatedMerged.route, "qq_dev_brief");
  assert.equal(relatedMerged.brief_stage, "pr_merged");
  assert.equal(relatedMerged.event_key, "pr:170:merged");
  assert.equal(relatedMerged.subject_key, "qq-brief-pr:170:merged");
  assert.deepEqual(relatedMerged.refs_issues, [106]);

  // 2. Refs #107 -> BOTH triage/pr_merged_writeback AND ops/qq_dev_brief
  const refsMerged = classifyGitHubWebhook(
    "pull_request",
    makeMergedPr({
      number: 171,
      title: "fix(core): stabilize L1 handshake",
      body: "Refs #107",
    }),
    opts,
  );
  assert.equal(refsMerged.action, "dispatch");
  assert.equal(refsMerged.dispatches.length, 2);
  assert.equal(refsMerged.dispatches[0].role, "triage");
  assert.equal(refsMerged.dispatches[0].route, "pr_merged_writeback");
  assert.deepEqual(refsMerged.dispatches[0].refs_issues, [107]);
  assert.equal(refsMerged.dispatches[1].role, "ops");
  assert.equal(refsMerged.dispatches[1].route, "qq_dev_brief");
  assert.equal(refsMerged.dispatches[1].brief_stage, "pr_merged");
  assert.equal(refsMerged.dispatches[1].event_key, "pr:171:merged");
  assert.deepEqual(refsMerged.dispatches[1].refs_issues, [107]);

  // 3. docs/chore/ci merged WITH Fixes #81 -> triage/pr_merged_writeback ONLY, NO ops/qq_dev_brief
  for (const title of [
    "docs(compatibility): record speaker findings",
    "chore(release): update version",
    "ci(macos): fix workflow",
  ]) {
    const res = classifyGitHubWebhook(
      "pull_request",
      makeMergedPr({ number: 172, title, body: "Fixes #81" }),
      opts,
    );
    assert.equal(res.action, "dispatch");
    assert.equal(res.dispatches.length, 1);
    assert.equal(res.role, "triage");
    assert.equal(res.route, "pr_merged_writeback");
  }
});

test("handleGitHubWebhook forwards qq_dev_brief S2/S3/S4 envelopes with brief_stage and event_key and isolates ops failures", async () => {
  const env = {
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

  // 1. S2 issues.labeled confirmed -> ORCA_OPS_WEBHOOK_URL
  const s2Res = await handleGitHubWebhook(
    makeRequest("issues", "brief-del-1", {
      action: "labeled",
      repository: { full_name: REPO },
      sender: { login: "cozyting-triage[bot]" },
      label: { name: "confirmed" },
      issue: {
        number: 155,
        state: "open",
        title: "[反馈/bug] 播放中断",
        html_url: "https://github.com/JasirVoriya/cozyting/issues/155",
        labels: [{ name: "bug" }, { name: "confirmed" }],
      },
    }),
    env,
    { fetchImpl, cache },
  );
  assert.equal(s2Res.status, 202);
  const s2Json = await s2Res.json();
  assert.equal(s2Json.forwarded.length, 1);
  assert.equal(s2Json.forwarded[0].route, "qq_dev_brief");
  assert.equal(s2Json.forwarded[0].brief_stage, "confirmed");
  assert.equal(s2Json.forwarded[0].event_key, "issue:155:confirmed");
  assert.equal(forwarded[0].url, env.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[0].body.cozyting_route.route, "qq_dev_brief");
  assert.equal(forwarded[0].body.cozyting_route.brief_stage, "confirmed");
  assert.equal(forwarded[0].body.cozyting_route.event_key, "issue:155:confirmed");
  assert.equal(forwarded[0].body.cozyting_route.subject_key, "qq-brief-issue:155:confirmed");
  assert.deepEqual(forwarded[0].body.cozyting_route.refs_issues, [155]);

  // 2. S3 pull_request.opened -> fans out to BOTH reviewer AND ops
  const s3Payload = {
    action: "opened",
    repository: { full_name: REPO },
    sender: { login: "cozyting-developer[bot]" },
    pull_request: {
      number: 160,
      draft: false,
      title: "fix(core): stabilize reconnect",
      body: "Refs #155",
      html_url: "https://github.com/JasirVoriya/cozyting/pull/160",
      user: { login: "cozyting-developer[bot]" },
      labels: [],
      head: { repo: { full_name: REPO }, sha: "abc", ref: "fix/issue-155" },
      base: { repo: { full_name: REPO } },
    },
  };
  const s3Res = await handleGitHubWebhook(
    makeRequest("pull_request", "brief-del-2", s3Payload),
    env,
    { fetchImpl, cache },
  );
  assert.equal(s3Res.status, 202);
  const s3Json = await s3Res.json();
  assert.equal(s3Json.role, "reviewer");
  assert.equal(s3Json.forwarded.length, 2);
  assert.equal(forwarded[1].url, env.ORCA_REVIEWER_WEBHOOK_URL);
  assert.equal(forwarded[1].body.cozyting_route.route, "pr_auto_review");
  assert.equal(forwarded[2].url, env.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[2].body.cozyting_route.route, "qq_dev_brief");
  assert.equal(forwarded[2].body.cozyting_route.brief_stage, "pr_opened");
  assert.equal(forwarded[2].body.cozyting_route.event_key, "issue:155:pr_opened");
  assert.deepEqual(forwarded[2].body.cozyting_route.refs_issues, [155]);

  // 3. S3 fan-out when ops is down still succeeds for reviewer (202)
  const s3OpsDownRes = await handleGitHubWebhook(
    makeRequest("pull_request", "brief-del-3", s3Payload),
    env,
    {
      fetchImpl: async (url) => {
        if (url === env.ORCA_OPS_WEBHOOK_URL) {
          return new Response("ops down", { status: 500 });
        }
        return new Response("ok", { status: 200 });
      },
      cache,
    },
  );
  assert.equal(s3OpsDownRes.status, 202);
  const s3OpsDownJson = await s3OpsDownRes.json();
  assert.equal(s3OpsDownJson.forwarded.length, 1);
  assert.equal(s3OpsDownJson.forwarded[0].role, "reviewer");
  assert.equal(s3OpsDownJson.failed.length, 1);
  assert.equal(s3OpsDownJson.failed[0].role, "ops");

  // 4. S4 pull_request.closed merged -> fans out to BOTH triage AND ops
  const s4Res = await handleGitHubWebhook(
    makeRequest("pull_request", "brief-del-4", {
      action: "closed",
      repository: { full_name: REPO },
      sender: { login: "cozyting-reviewer[bot]" },
      pull_request: {
        number: 160,
        merged: true,
        title: "fix(core): stabilize reconnect",
        body: "Refs #155",
        html_url: "https://github.com/JasirVoriya/cozyting/pull/160",
        user: { login: "cozyting-developer[bot]" },
        labels: [],
        head: { repo: { full_name: REPO }, sha: "abc", ref: "fix/issue-155" },
        base: { repo: { full_name: REPO } },
      },
    }),
    env,
    { fetchImpl, cache },
  );
  assert.equal(s4Res.status, 202);
  const s4Json = await s4Res.json();
  assert.equal(s4Json.forwarded.length, 2);
  assert.equal(forwarded[3].url, env.ORCA_TRIAGE_WEBHOOK_URL);
  assert.equal(forwarded[3].body.cozyting_route.route, "pr_merged_writeback");
  assert.equal(forwarded[4].url, env.ORCA_OPS_WEBHOOK_URL);
  assert.equal(forwarded[4].body.cozyting_route.route, "qq_dev_brief");
  assert.equal(forwarded[4].body.cozyting_route.brief_stage, "pr_merged");
  assert.equal(forwarded[4].body.cozyting_route.event_key, "pr:160:merged");
  assert.deepEqual(forwarded[4].body.cozyting_route.refs_issues, [155]);
});
