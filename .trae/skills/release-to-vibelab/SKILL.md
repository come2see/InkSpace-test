---
name: release-to-vibelab
description: >-
  Use this skill when the user asks to release, update, or inspect PICO VibeLab
  applications using the Git-like 5-command workflow (`init`, `add`, `commit`,
  `push`, `state`) provided by `release_cli` (`pico-release-cli-us` or `pico-release-cli-row`), including
  initializing or syncing `vibelab.yaml`, validating local assets/Git state and
  private repo Deploy Keys (`add`), auto-routing cloud draft saves and web
  preview links (`commit`), submitting build/review (`push`), inspecting release
  state and rejection diagnostics (`state`), or developing and testing the
  `release_cli` package.
---

# VibeLab Release CLI (`release-to-vibelab`) Skill Guide

## Region selection

Resolve the user's target region before running commands. Use `pico-release-cli-us`
with the US Auth profile, or `pico-release-cli-row` with the ROW Auth profile.
The examples below use US; substitute the matching Release command suffix for
ROW. Regions are selected when building the package, so installing or rebuilding
Auth alone does not change an existing Release bundle. The regional service configuration is:

| Region | Business API | ImageX control endpoint |
| --- | --- | --- |
| US | `https://developer-us.picoxr.us` | `https://imagex-upload.tiktokv.us` |
| ROW | `https://developer-sg.picoxr.com` | `https://imagex-ap-singapore-1.bytevcloudapi.com` |

Both regions use `https://developer-global.picoxr.com` for web previews.

For local source execution, explicitly build the selected region first:
build `auth_cli`, then `release_cli`, with the same `PICO_AUTH_REGION=us` or
`PICO_AUTH_REGION=row` value. Release's declaration build reads the local Auth
package's generated types, so these builds must run in that order. Then invoke dist.

`release_cli` encapsulates the entire PICO Vibe Lab application release lifecycle into a **Git-like 5-command model (`init`, `add`, `commit`, `push`, `state`)**. Whether publishing a brand-new application or updating an already online application (metadata/asset InfoUpdate or new build VersionUpdate), the workflow uses these five commands, with `init` needed only when the workspace must be initialized or synchronized.

---

## 1. Resolving the `pico-release-cli-us` Executable (`release_cli`)

Before running commands, resolve the CLI entrypoint from `release_cli`:

1. **Installed Public CLI**:
   ```bash
   pico-release-cli-us --version
   ```
   If unavailable, ask the user to install the approved Release CLI distribution for their selected region. Do not guess a package scope or registry.
2. **Local Repository Build** (`release_cli` inside `pico_cloud_cli`):
   - Check `<repo_root>/release_cli/dist/src/cli/main.js`.
   - For a fresh checkout, install and build Auth before Release so the local dependency's declarations exist. The examples use US; substitute `row` in both build commands for ROW:
     ```bash
     npm --prefix /path/to/pico_cloud_cli/auth_cli install
     PICO_AUTH_REGION=us npm --prefix /path/to/pico_cloud_cli/auth_cli run build
     npm --prefix /path/to/pico_cloud_cli/release_cli install
     PICO_AUTH_REGION=us npm --prefix /path/to/pico_cloud_cli/release_cli run build
     ```
   - Invoke via `node /path/to/pico_cloud_cli/release_cli/dist/src/cli/main.js ...` (or global `pico-release-cli-us` if installed from `release_cli`).

---

## 2. Core Rules for Agent Execution (Mandatory)

1. **Always Pass `--json`**:
   - Every lifecycle command executed by an Agent MUST include `--json`. Help and version probes produce text; parse JSON only for lifecycle commands.
   - On success (exit code `0`), `stdout` emits a JSON line: `{"ok":true,"data":...}`. JSON mode suppresses progress output.
   - On failure (non-zero exit code), `stderr` emits a single JSON line: `{"ok":false,"error":{"code":"...","message":"...","action":"...","details":{...}}}`.
2. **Never Blindly Retry `WRITE_OUTCOME_UNKNOWN` (Exit Code `5`)**:
   - `GET` requests use bounded retries for temporary network failures and HTTP `408`, `429`, or `5xx` responses and recognized temporary backend errors (including code `10000`).
   - `POST` write requests (first-time `add`, `commit`, and `push`) **never auto-retry** on network failures or HTTP `408`, `429`, or `5xx` responses or recognized temporary backend errors (except a single retry after refreshing credentials on HTTP `401`).
   - On exit code `5` (`WRITE_OUTCOME_UNKNOWN`), inspect server state with `pico-release-cli-us --json state <app_id>` before repeating a write. First-time `add` also creates a cloud draft. If its outcome is uncertain and no app ID is available, ask the user to inspect their VibeLab applications or provide sanitized diagnostics to the maintainer; do not run `add` again blindly.
   - For a known application, recovery marks `details.write_outcome` as `committed` only when the server draft matches every submitted content field, version identity, update type, and release channel. Inspect the restored draft before proceeding. Incomplete or mismatched reads remain `unknown` with `retryable: false`.
   - Initial creation may return `candidate_app_ids` as discovery hints. Never bind by name alone, and never interpret an empty candidate list as proof that creation failed.
   - If `push --wait` fails after submission, preserve `details.submitted: true`, `app_id`, `version_id`, `draft`, and `submission`; continue with `state --watch` instead of repeating `push`.
3. **Private GitHub Repositories (`repo_visibility: private`) & Deploy Keys**:
   - When `build.repo_visibility` is `private`, running `pico-release-cli-us --json add` (and `commit`) automatically fetches the repository's read-only SSH Deploy Key and returns `deploy_key: { repo_url, title, public_key, settings_url }` in `data`.
   - **Before executing `push`** (which triggers remote repository clone and build validation), you MUST present `public_key` (Title: `PICO Vibe Lab`) and `settings_url` (`<repo_url>/settings/keys`) to the user and verify the read-only Deploy Key has been added to GitHub.
4. **Web Preview & Agreement Confirmation Between `commit` and `push`**:
   - `pico-release-cli-us --json commit` automatically saves the cloud draft and returns `data.preview_url`:
     `https://developer-global.picoxr.com/vibelab/myapp/<app_id>/versions/<version_id>/edit?from=cli&update_type=<0|1|2>`
   - Present `data.preview_url` to the user after `commit` and **before `push`**, so the user can open it in a browser to preview/modify the uploaded draft content, and **explicitly remind the user to check the box agreeing to the relevant agreements on the web page** before running `push`.
5. **Switching Update Types on an Existing Draft Requires User Confirmation + `--yes`**:
   - An online app can have at most one editing draft at a time. If an `InfoUpdate` draft already exists and the local changes now require a `VersionUpdate` (or vice versa), `commit` needs to delete the conflicting draft before creating the new one.
   - In non-interactive mode (`--json`), omitting `--yes` (`-y`) when a draft conflict exists causes `commit` to abort with exit code `2` (`ARGUMENT_INVALID`). Confirm with the user first, then run `pico-release-cli-us --json --yes commit`.
6. **Authentication & Secret Hygiene**:
   - The CLI consumes the selected region's local Auth state. Return sanitized `error.code`, `error.message`, and `error.action` on failure. Use Auth `status` in the same user and credential-store context before recovery.
   - For `AUTH_PENDING`, preserve the current request and use the public Auth `resume_command` using the same regional CLI. A login wait timeout preserves valid pending state; do not force a replacement or logout. Check current status after a context mismatch or superseded request, and do not repeat Release writes automatically.
   - For `STORE_UNAVAILABLE`, check storage access and rerun Auth `status`; logout cannot repair an unreadable record. For a rejected Auth request, check the clock and Auth configuration before retrying unchanged inputs.
   - Never print tokens, private keys, or authorization headers to logs.

---

## 3. Command Reference (Git-like 5-Command Model)

### Global Options & Environment Variables

| CLI Flag | Environment Variable | Description |
| :--- | :--- | :--- |
| `--json` | - | Output structured JSON (`{ ok, data }` on `stdout`, `{ ok, error }` on `stderr`); disables interactive prompts |
| `-y, --yes` | - | Skip confirmation prompts (required when `commit` needs to discard a conflicting draft in `--json` or CI mode) |
| - | `VIBELAB_ENDPOINT` | Override the business API origin with a confirmed service setting; defaults are `https://developer-us.picoxr.us` (US) and `https://developer-sg.picoxr.com` (ROW) |

Endpoint overrides must contain only protocol and host, use HTTPS except for localhost HTTP,
and come from confirmed service settings. Preview links keep
`https://developer-global.picoxr.com` even when the business API origin is overridden. Keep one region, endpoint, and local workspace throughout a
release; synchronize configuration/state before changing the target environment.

> When `[app_id]` or `--app <app_id>` is omitted, the CLI prioritizes `app.id` in `vibelab.yaml` and falls back to `.vibelab/state.json` in the current working directory.

### The 5 Core Commands

| Command | Git Analogy | Description & Behavior |
| :--- | :--- | :--- |
| `pico-release-cli-us init [--from-app <app_id>] [--force]` | `git init` / `git clone` | **Initialize release project**: Creates `vibelab.yaml` template and adds `.vibelab/` to `.gitignore`. When `--from-app <app_id>` is passed, pulls remote `editing_version` (or `online_version`), writes `vibelab.yaml` (with `app.id` and `uri:` asset references), and initializes `.vibelab/state.json`. |
| `pico-release-cli-us add` | `git add` | **Stage, validate & allocate `app.id`**: Validates `vibelab.yaml` schema and local assets (format, exact pixel dimensions, byte size), and inspects Git `HEAD` / working tree status. A missing first commit or dirty tree produces warnings during `add`; `commit` and `push` require a valid configured or local commit SHA. If `build.repo_visibility: private`, fetches the GitHub read-only Deploy Key (`deploy_key`). If `app.id` is not yet configured in `vibelab.yaml` (or `.vibelab/state.json`), uploads assets, creates the initial cloud draft (`POST /api/v1/apps/save` with `app_id="0", version_id="0"`), and writes `app.id` in place into `vibelab.yaml` (and `.vibelab/state.json`). |
| `pico-release-cli-us commit [--app <app_id>]` | `git commit` | **Update cloud draft & output preview URL**: Updates the existing cloud draft for the linked `app.id` (from `vibelab.yaml` or `.vibelab/state.json`): routes to in-place initial draft update (`version_update`), online metadata/asset update (`info_update`, `update_type=1`), or online new build release (`version_create`, `update_type=2`), uploads changed assets with SHA-256 caching, updates `.vibelab/state.json`, and returns `preview_url` + agreement `notice`. |
| `pico-release-cli-us push [--wait] [--interval 10s] [--timeout 30m]` | `git push` | **Submit for build & review**: Directly submits the committed cloud draft for build validation and review (`POST /api/v1/app-versions/review-submissions`) without overwriting any adjustments made on the web preview page; blocks if `commit` has not been run yet. `--wait` polls every `--interval` until build/review reaches a terminal state. |
| `pico-release-cli-us state [app_id] [--watch] [--interval 10s] [--timeout 30m] [--pending]` | `git status` | **Inspect release state & diagnostics**: Aggregates app detail, version history, editing version detail (`review_records`, `rejection_issues`), synchronizes the currently bound workspace draft and review state without inferring commit from a SHA alone, automatically fetches `pending_version` (`use_pending_info=true`) when a pending InfoUpdate exists (or `--pending` is passed), and outputs actionable `next_action` guidance. `--watch` polls while in `Review` or `BuildValidating`. |

### How `add` and `commit` Route Draft Operations

| Stage & State | `data.mode` / `data.created_draft` | Underlying API & Behavior |
| :--- | :--- | :--- |
| `add`: No `app.id` in `vibelab.yaml` (and no `app_id` in `.vibelab/state.json`) | `created_draft: true` | Uploads assets, creates initial app draft (`POST /api/v1/apps/save` with `app_id="0", version_id="0"`), writes `app.id` into `vibelab.yaml` and `.vibelab/state.json`, returns `app_id`, `version_id`, and `preview_url`. |
| `add`: `app.id` already present in `vibelab.yaml` | `created_draft: false` | Validates local config and assets, syncs `.vibelab/state.json` to match `vibelab.yaml`'s `app.id` without creating a duplicate draft. |
| `commit`: No `app.id` in `vibelab.yaml` or `.vibelab/state.json` | Error (`STATE_MISSING`, exit code `7`) | `commit` never creates a new app; prompts to run `pico-release-cli-us add` first. |
| `commit`: Never-online app with editable initial draft (`Draft` / `ReviewFail` / `BuildFailed`) | `mode: "version_update"` | Incrementally uploads changed assets and updates the initial draft created in `add` with the latest `commit_sha` (`POST /api/v1/apps/save`). |
| `commit`: Online app, no conflicting draft, `version.name` matches `online_version` (and no explicit changed `build.commit_sha`) | `mode: "info_update"` | Saves `InfoUpdate (update_type=1)` (`POST /api/v1/app-versions/save`), inheriting `repo_url`, `version_name`, and `commit_sha` from the online version without triggering a code rebuild. |
| `commit`: Online (or Offline) app, `version.name` (or explicit `build.commit_sha`) differs from `online_version` | `mode: "version_create"` | Saves `VersionUpdate (update_type=2)` (`POST /api/v1/app-versions/save`), triggering a new build when submitted. |
| `commit`: Online app with existing editable draft of the **same** `update_type` | `mode: "version_update"` | Overwrites the existing `editing_version` in place (`POST /api/v1/app-versions/save`). |
| `commit`: Online app with existing editable draft of a **different** `update_type` | `mode: "info_update"` or `"version_create"` | After confirmation (`--yes` in `--json` mode), deletes the old draft (`POST /api/v1/app-versions/delete`, recorded in `data.replaced_version_id`) and creates a new draft of the target `update_type`. |

---

## 4. `vibelab.yaml` Schema & Asset Specifications

### Configuration Schema

Fill the empty metadata, version, build, and asset fields emitted by `init` with confirmed values. The example below shows a configured project. A real local or configured 40-character commit SHA is required before `commit` or `push`; `add` can create the first draft with a 40-zero placeholder before the first Git commit.

```yaml
app:
  id: "1001"                        # Optional initially; auto-populated in place by `add` (or `init --from-app`)
  name: My Vibe App                 # Required, trimmed 1-50 chars
  slogan: One-line summary          # Required, trimmed 1-80 chars
  description: Full description     # Required, trimmed 1-1000 chars
  tags: [vibelab_server_vibe_app_tag_casual_puzzle] # Required: exactly 1 preset content tag key from the Content Tag Keys table below; avoid `vibelab_server_all_apps_type_other` whenever a specific tag fits
  category: game                    # Required: game | application
  icon: assets/icon.png             # Required: local file path or uri:<remote_uri>
  landscape: assets/landscape.png   # Required: local file path or uri:<remote_uri>
  detail_images:                    # Required: 1-7 items, local file path or uri:<remote_uri>
    - assets/detail-1.png
    - assets/detail-2.png
    - assets/detail-3.png
    - assets/detail-4.png
    - assets/detail-5.png
  videos:                           # Optional: 0-3 items (defaults to [])
    - file: assets/demo.mp4
      cover: assets/demo-cover.png
version:
  name: 1.0.0                       # Required, trimmed 1-50 chars
  notes: Initial release notes      # Required, trimmed 1-1000 chars
build:
  repo_url: https://github.com/owner/repo  # Required: must match https://github.com/<owner>/<repo>(.git)
  repo_visibility: public           # Required: public | private
  commit_sha: 0123456789abcdef0123456789abcdef01234567  # Optional: exactly 40 hex chars; falls back to local `git rev-parse HEAD` when omitted
  tech_stack: unity                 # Required: preset (`android_spatial` | `unity` | `ue` | `godot`) or custom string (<= 20 chars)
  ai_tool: Trae CLI                 # Required: preset (`Claude Code` | `Codex CLI` | `Cursor` | `GitHub Copilot` | `Trae CLI`) or custom string (<= 20 chars)
  ai_model: doubao-seed             # Required, non-empty string
  features:                         # Required, at least 1 item:
    - hand_tracking                 #   body_tracking | hand_tracking | eye_tracking | expression_simulation |
                                    #   avatar | mixed_reality | mixed_reality_capture | controller_support | none
                                    #   Note: `none` is mutually exclusive with all other features
  teammates: []                     # Optional: 0-3 unique strings, each <= 20 chars
```

#### Content Tag Keys (`app.tags`)

- **Single-select key in config**: `app.tags` MUST contain **exactly 1** preset key from the table below (do not write display labels, Chinese text, custom values, or multiple distinct tags into `vibelab.yaml`). The CLI trims and deduplicates identical keys, then rejects empty, non-key, custom, or multiple distinct tags. Update older ROW/US custom, label-based, or multi-tag configurations before `add`, `commit`, or `push`.
- **English display to users**: When presenting tag choices or displaying the chosen tag to users, always show the English display label from the table below rather than raw `vibelab_server_*` keys (interactive `pico-release-cli-us init` also renders these English labels and writes the corresponding key).
- **Avoid "Other" whenever possible**: Always select the closest specific category among the first 10 tags. Only use `vibelab_server_all_apps_type_other` as a last resort when none of the 10 specific categories apply (`add` emits a warning if it is used).
- **`init --from-app` verification**: The CLI keeps the first valid preset key and falls back to `vibelab_server_all_apps_type_other` when none matches; verify the imported tag before committing.

| Config Key (`app.tags[0]`) | Display Label |
| :-- | :-- |
| `vibelab_server_vibe_app_tag_utility` | Utilities |
| `vibelab_server_vibe_app_tag_productivity` | Productivity |
| `vibelab_server_vibe_app_tag_education` | Education |
| `vibelab_server_vibe_app_tag_social_lifestyle` | Social & lifestyle |
| `vibelab_server_vibe_app_tag_media_entertainment` | Entertainment |
| `vibelab_server_vibe_app_tag_strategy` | Strategy |
| `vibelab_server_vibe_app_tag_role_playing` | Role-playing |
| `vibelab_server_vibe_app_tag_casual_puzzle` | Casual & puzzle |
| `vibelab_server_vibe_app_tag_action_shooter` | Action & shooter |
| `vibelab_server_vibe_app_tag_competitive` | Competitive |
| `vibelab_server_all_apps_type_other` | Other (avoid unless no specific tag fits) |

### Asset Validation Rules

| Asset Type | Config Path | Kind | Allowed Formats | Exact Dimensions | Max Size | Count |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| App Icon | `app.icon` | Image | `.jpg` / `.jpeg` / `.png` | `1024x1024` | `4 MB` | 1 (required) |
| Landscape Poster | `app.landscape` | Image | `.jpg` / `.jpeg` / `.png` | `2560x1440` | `5 MB` | 1 (required) |
| Detail Images | `app.detail_images[]` | Image | `.jpg` / `.jpeg` / `.png` | `2560x1440` | `5 MB` | `1-7` |
| Video File | `app.videos[].file` | Video | `.mp4` | Any | `> 0 MB, <= 100 MB` | `0-3` |
| Video Cover | `app.videos[].cover` | Image | `.jpg` / `.jpeg` / `.png` | `2560x1440` | `5 MB` | 1 per video |

- **Remote Asset Prefix (`uri:`)**: Values starting with `uri:` (e.g., `uri:vibe-lab/icon.png`, generated by `pico-release-cli-us init --from-app`) bypass local file validation and upload, preserving the existing remote URI. Replace with a local path to upload a new file.
- **Local State & Upload Cache**:
  - `.vibelab/state.json`: Stores `app_id`, `version_id`, `update_type`, `drafts`, and resolved `assets` URIs. Never stores credentials.
  - `.vibelab/cache.json`: Maps SHA-256 hashes within the selected regional CLI and service configuration to uploaded ImageX URIs. Identical files reuse cached URIs in that scope; another scope uploads them again.

---

## 5. Standard End-to-End Workflows

### Workflow 1: First-Time App Creation & Review Submission
1. **Initialize config**:
   ```bash
   pico-release-cli-us --json init
   ```
2. **Edit `vibelab.yaml` and prepare compliant assets**.
3. **Stage, validate & allocate `app.id` (`add`)**:
   ```bash
   pico-release-cli-us --json add
   ```
   - Verify `data.valid === true`; on first run, `add` creates the initial cloud draft (`data.created_draft === true`) and writes `app.id` into `vibelab.yaml` (and `.vibelab/state.json`).
   - If `data.deploy_key` is returned (`repo_visibility: private`), present `data.deploy_key.public_key` (Title: `PICO Vibe Lab`) and `data.deploy_key.settings_url` to the user and ensure the Deploy Key is added to GitHub before `push`.
4. **Commit and push code + `vibelab.yaml` (with `app.id`) to GitHub** so the remote repository has the latest `commit_sha`.
5. **Update cloud draft with final `commit_sha` & get preview URL (`commit`)**:
   ```bash
   pico-release-cli-us --json commit
   ```
   - Updates the initial draft (`mode: "version_update"`) with the latest `commit_sha`.
   - Present `data.preview_url` (`https://developer-global.picoxr.com/vibelab/myapp/<app_id>/versions/<version_id>/edit?from=cli&update_type=<0|1|2>`) to the user so they can preview/edit the uploaded draft in a browser, and **remind the user to check the agreement checkbox on the web page** before running `push`.
6. **Submit review (`push`)**:
   ```bash
   # Submit and poll until build/review reaches a terminal state:
   pico-release-cli-us --json push --wait --interval 10s --timeout 30m
   # Or submit immediately without blocking:
   pico-release-cli-us --json push
   ```
7. **Check state & diagnostics (`state`)**:
   ```bash
   pico-release-cli-us --json state
   ```

### Workflow 2: Update an Already Online App (Metadata/Assets vs. New Code Build)
1. **Sync workspace if `.vibelab/state.json` is not present locally**:
   ```bash
   pico-release-cli-us --json init --from-app <app_id> --force
   ```
2. **Edit `vibelab.yaml`**:
   - **For Info Update (metadata/assets only, no rebuild)**: Edit `app.*` or `version.notes` while keeping `version.name` and `commit_sha` unchanged.
   - **For Version Update (new build release)**: Push new code to GitHub and update `version.name` (and/or `build.commit_sha`).
3. **Stage & validate (`add`)**:
   ```bash
   pico-release-cli-us --json add
   ```
4. **Save cloud draft (`commit`)**:
   ```bash
   pico-release-cli-us --json commit
   ```
   - Automatically selects `info_update` (`update_type = 1`) or `version_create` (`update_type = 2`), or updates an existing draft in place (`version_update`).
   - Share `data.preview_url` with the user and remind them to check the agreement checkbox on the web page.
5. **Submit review (`push`) & inspect (`state`)**:
   ```bash
   pico-release-cli-us --json push --wait
   pico-release-cli-us --json state
   ```

### Workflow 3: Modify an Existing Draft or Resubmit After Rejection
When `state` reports `ReviewFail (3)`, `BuildFailed (6)`, or `Draft (1)`:
1. Inspect `editing_version.rejection_issues` and `next_action` from `pico-release-cli-us --json state`.
2. Fix `vibelab.yaml`, assets, or code, then run the exact same sequence:
   ```bash
   pico-release-cli-us --json add
   pico-release-cli-us --json commit
   # Verify preview_url & agreement checkbox in browser
   pico-release-cli-us --json push --wait
   ```

---

## 6. Exit Codes & Error Handling Matrix

| Exit Code | Error Code (`error.code`) | Meaning | Agent Recovery Action |
| :---: | :--- | :--- | :--- |
| `0` | - | Success | Parse `data` from the JSON object on `stdout` |
| `1` | `UNKNOWN` / `PROTOCOL_ERROR` | Unexpected runtime error or malformed API response | Preserve the sanitized error details and verify CLI/backend compatibility |
| `2` | `ARGUMENT_INVALID` / `CONFIG_INVALID` | Invalid CLI flags, `vibelab.yaml` schema/asset error, or missing `--yes` when replacing a conflicting draft in non-interactive mode | Inspect `error.details.issues` or `error.message`, fix inputs, and run `pico-release-cli-us --json add` |
| `3` | `NOT_LOGGED_IN` / `AUTH_PENDING` / `EXPIRED` / `OAUTH_FAILED` / `AUTH_SIGN_FAILED` / `STORE_UNAVAILABLE` | Missing, pending, expired, rejected, or inaccessible Auth state | Follow Authentication & Secret Hygiene and the safe `error.action`; preserve pending requests and check store access before recovery |
| `4` | `NETWORK_TEMPORARY` | `GET` request failed after retries or auth refresh network failure | Check network connectivity and retry |
| `5` | `WRITE_OUTCOME_UNKNOWN` | `POST` write request (including first-time `add`) encountered a temporary transport or backend error; inspect `details.write_outcome` and recovery evidence | Inspect `state` for a known app ID before retrying; if initial creation returned no ID, inspect VibeLab or contact the maintainer first |
| `6` | `BUSINESS_REJECTED` / `INVALID_STATUS` | Backend returned a non-temporary non-zero `code` (`details.backend_code`) or operation is invalid for current app/version status | Run `pico-release-cli-us --json state [app_id]` and follow `error.action` |
| `7` | `STATE_MISSING` / `STATE_CONFLICT` | Missing `app_id`/`version_id` in `.vibelab/state.json` or corrupted state JSON | Follow `error.action`; `commit` accepts `--app`, while `state` accepts a positional ID. Resolve app-ID conflicts or workspace locks, or synchronize with `init --from-app <app_id> --force` when replacing local configuration is intended |
| `8` | `UPLOAD_FAILED` | ImageX upload failed | Previously uploaded assets are cached in `.vibelab/cache.json`; re-run `commit` or `push` after checking network/assets |
| `9` | `REVIEW_REJECTED` | `push --wait` ended in `ReviewFail (3)` or `BuildFailed (6)` | Inspect `error.details.rejection_issues`, fix issues, and run `add -> commit -> push` |
| `10` | `WAIT_TIMEOUT` | Polling exceeded `--timeout` while still in `Review` or `BuildValidating` | Poll again later using `pico-release-cli-us --json state [app_id] --watch` |
| `130` | `USER_CANCELLED` | Interactive confirmation declined | Stop and respect user cancellation |

---

## 7. Developing, Testing & Publishing `release_cli`

When modifying the `release_cli` package (`pico_cloud_cli/release_cli`):

1. **Quality Gate**:
   ```bash
   npm --prefix /path/to/pico_cloud_cli/auth_cli install
   PICO_AUTH_REGION=us npm --prefix /path/to/pico_cloud_cli/auth_cli run build
   npm --prefix /path/to/pico_cloud_cli/release_cli install
   PICO_AUTH_REGION=us npm --prefix /path/to/pico_cloud_cli/release_cli run quality
   PICO_AUTH_REGION=us npm --prefix /path/to/pico_cloud_cli/release_cli run pack:check
   ```
   The packed payload must contain `dist/src`, `LICENSE`, `README.md`, `ThirdPartyNoticeText.txt`, and the staged `package.json` only.
2. **Standalone ImageX Upload Test**:
   ```bash
   npm --prefix /path/to/pico_cloud_cli/release_cli run --silent test:upload -- /absolute/path/to/icon.png
   ```
3. **Public Release Verification** (run from the repository root with an approved version):
   ```bash
   npm run test:release
   npm run release:notices
   npm run release:verify -- --package release --region us --distribution public --version=x.y.z
   ```
   Publish only the verified tarball under `.publish/release/us/public/artifacts/` (or the matching `row` directory); do not publish directly from `release_cli/`.
