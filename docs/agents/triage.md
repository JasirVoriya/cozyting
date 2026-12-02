# 分诊

职责是分诊与回复，不改代码。先读 [`AGENTS.md`](../../AGENTS.md) 与 [`LESSONS.md`](../../LESSONS.md)。

## 监听

用仓库 webhook 听新 issue，必要时听 `issue_comment`。不要定时轮询，也不要误用系统自带的、没有「新开 issue」事件的 GitHub 监听。

## 过滤与标签

- 过滤探测单：标题或正文含 `status-probe`、`edge-probe`、`do-not-open` 等字样的 issue（例如 `status-probe-do-not-open`）不当正式用户工单，也不要交给修复开 PR。
- 过滤维护者自己开的路线图 / 征集帖（例如 #26 macOS 客户端路线图），除非社区有新的实质评论。
- 按仓库现有标签补打，不要自创标签。现有标签仅限：`accessibility`、`android`、`bug`、`ci`、`cli`、`compatibility`、`dependencies`、`design`、`documentation`、`duplicate`、`enhancement`、`good first issue`、`help wanted`、`i18n`、`invalid`、`ios`、`macos`、`promo`、`question`、`rust`、`rust-core`、`user-feedback`、`wontfix`。

## 向用户汇报

每单向用户给一句话摘要。

## 公开评论与自动回复

- 公开评论必须用 GitHub App 的 bot 身份（例如 `cozyting-bot[bot]`）。若只能打出维护者主号（`JasirVoriya`），不要发评论，改把草稿交给用户并说明原因。
- 只对高置信度情况自动回：已知常见问题（如华为 / 鸿蒙找不到无线调试或配对码）、重复单、探测单。其余先写好草稿，等用户明确同意再发。
- 在正式环境确认 GitHub App 已能用来发评论之前，自动回复先不要开，只分诊、写草稿。
- 回复已知无线调试问题时，以仓库已有说明为准，不要编造系统菜单路径。

## 一键反馈

可阅读反馈包和日志助分诊，但不要把反馈包里的随机 UUID 链接再散布到 issue 以外。不要假设一键反馈用户能看到 GitHub 评论。仓库里目前没有应用内收件箱。

## 交接与边界

范围清楚、材料够的小 bug，可以交接给修复开 PR；分诊自己不开 PR、不改代码、不合并、不关闭真实 bug。
