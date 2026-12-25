# Release notes contract / 发版说明规范

Applies to every Bako release, regardless of who writes it (human, coding agent, workflow, or CI).

## Before tagging

1. Compare the complete release range from the previous published tag to the candidate commit. Review development requests, shipped fixes from `logs.bako.run`, and all user-facing changes across app features, crashes/stability, compatibility, models/engines, downloads, performance, privacy/security, UI and website. Prioritize crashes, data/security issues and user-requested fixes before cosmetic polish. Do not claim unverified or unfinished work is fixed.
2. Create or update `docs/releases/<tag>.md` **before** tagging. Start both language sections with a compact **complete** summary: group related changes, but represent every material shipped change in both summaries. The English and Chinese summaries must have the same coverage and priority. Use short, plain-language bullets; put evidence, implementation details, issue links, and upgrading instructions below the summaries.
3. Each summary must have **1–6 unindented `- ` bullets**, and the joined plain-text bullets (including `- ` markers and newlines) must fit **600 UTF-16 code units** per language. These are the installed app's limits, not an optional writing target. Aim below the hard limit (e.g. 540) where possible. When there are fewer than six summary bullets, use paragraphs or numbered lists for subsequent detail, so older clients do not pick up unintended `- ` bullets. Never rely on automatic truncation; rewrite or group items until the entire summary fits.
4. Run `python3 tools/check_release_notes.py --tag vX.Y.Z` and fix errors before tagging. The gate mirrors the installed app's extraction and rejects truncation or leaked detail bullets. Review coverage manually; a mechanical length check cannot establish whether the summary omitted a shipped change.
5. Publish the exact validated file as the GitHub Release body. The release workflow rejects missing/invalid notes and does not generate them from commit titles. If a Release already exists, the workflow synchronizes its body to the validated file before attaching artifacts. Manual releases/edits must follow the same gate and verify both displayed summaries; do not publish an unvalidated body.

## Required layout

```markdown
### What's New in Bako vX.Y.Z

- Concise shipped fixes and features.
- Another group of changes.

### Detailed changes

1. Additional context, verification and links.

<details>
<summary><strong>简体中文更新说明（点击展开）</strong></summary>

### Bako vX.Y.Z 更新内容

- 精简概括已完成的修复与功能。
- 另一组同样覆盖的改动。

### 详细更新内容

1. 补充上下文、验证结果、链接。

</details>
```

Use [v0.2.10](v0.2.10.md) as a concrete example; it demonstrates the six-bullet layout, with detailed notes following separately. Historical v0.2.7–v0.2.9 files predate this contract; existing published releases are not changed by adding this rule. If the app parser changes, keep the release gate compatible with installed old clients until those versions are no longer supported.
