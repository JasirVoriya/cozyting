# LESSONS.md

窝爱听（CozyTing）共用错题本。每踩一次坑就补一条。同一教训反复出现，再升格写进 [`AGENTS.md`](AGENTS.md)。不要把这里的条目复制到各工具配置里。

## 华为 / 鸿蒙找不到无线调试或配对码

这是已知常见问题，不要当成全新的未知 bug 从零排查。分诊在 App 身份已接好、允许自动回时，可按 [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md#21-华为--鸿蒙找不到无线调试或-6-位配对码) 的说明回复，不要编造系统菜单路径。若 App 身份尚未接好，只出草稿等用户同意。

## 探测单不当正式工单

标题或正文含 `status-probe`、`edge-probe`、`do-not-open` 等字样的 issue（例如 `status-probe-do-not-open`）是探测单，不要当正式用户工单处理，不要自动回复制造噪音，也不要交给开发开 PR（按需仅静默忽略或补打 `invalid`）。

## 个人仓库 Ruleset Bypass 不能添加 GitHub App

GitHub 个人仓库的 Branch Ruleset Bypass list 不支持直接添加 `Integration`（如 `GitHub Actions` 或自定义 GitHub App，API 会返回 `422`），仅支持 `RepositoryRole` 和 `DeployKey`。因此个人仓不能靠 `Restrict updates` + App 绕过，而应使用 `Require a pull request before merging`（1 approval）+ `Repository admin` 与 `release.yml` 专用 `DeployKey` 绕过：开发 Bot 既无法直推也无法自批自合，验收 Bot 通过 `Approve` + `Merge` 合并他人 PR。
