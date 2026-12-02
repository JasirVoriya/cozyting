# LESSONS.md

窝爱听（CozyTing）共用错题本。每踩一次坑就补一条。同一教训反复出现，再升格写进 [`AGENTS.md`](AGENTS.md)。不要把这里的条目复制到各工具配置里。

## 华为 / 鸿蒙找不到无线调试或配对码

这是已知常见问题，不要当成全新的未知 bug 从零排查。分诊在 App 身份已接好、允许自动回时，可按 [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md#21-华为--鸿蒙找不到无线调试或-6-位配对码) 的说明回复，不要编造系统菜单路径。若 App 身份尚未接好，只出草稿等用户同意。

## 探测单不当正式工单

标题或正文含 `status-probe`、`edge-probe`、`do-not-open` 等字样的 issue（例如 `status-probe-do-not-open`）是探测单，不要当正式用户工单处理，不要自动回复制造噪音，也不要交给开发开 PR；允许 `cozyting-triage[bot]` 直接打 `invalid` 并以 `not_planned` 关闭。

## 用主号执行公开写操作会显示成用户本人

AI 对 GitHub 的**公开写操作**（评论、打标签、开/改 PR、推代码、PR 审阅等）禁止使用维护者主号 `JasirVoriya`，只能用对应角色的 GitHub App（只读查询不受此限）。走主号发出去，会看起来像用户本人在操作。当前环境只能打出主号时，不要发，改交草稿并说明原因。

## 一键反馈用户往往看不到 GitHub 评论

App 内一键反馈由边缘网关代开 issue，反馈者往往没有 GitHub 账号，也看不到 issue 下的评论。不要假设评论就等于已经答到原反馈者（仓库目前没有应用内收件箱，未经要求不要自行开发这条通道）；**但有公开参考价值的问题仍应按规则正常在 Issue 下评论，供其他用户检索参考**。

## 个人仓库 Ruleset Bypass 不能添加 GitHub App

GitHub 个人仓库的 Branch Ruleset Bypass list 不支持直接添加 `Integration`（如 `GitHub Actions` 或自定义 GitHub App，API 会返回 `422`），仅支持 `RepositoryRole` 和 `DeployKey`。因此个人仓不能靠 `Restrict updates` + App 绕过，而应使用 `Require a pull request before merging`（1 approval）+ `Repository admin` 与 `release.yml` 专用 `DeployKey` 绕过：开发 Bot 既无法直推也无法自批自合，验收 Bot 通过 `Approve` + `Merge` 合并他人 PR。
