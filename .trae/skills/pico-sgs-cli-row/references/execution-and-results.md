# CLI execution and results

Before a command, read Run safely. For authentication or errors, read Recover login and Handle errors and protect credentials. For existing tasks, read Task identity and the matching query/download section; after download, use Inspect and deliver images / Deliver images for image tasks, or Inspect, repair, and recheck / Deliver a 3D model for 3D tasks.

## Run safely

Treat every user-supplied value as opaque data. Pass prompts, paths, URLs, URIs, IDs, timestamps,
and output prefixes as exactly one Bash argument using shell-safe quoting or escaping. Never splice
user text into options, operators, redirections, or command fragments. If a value cannot be
represented safely, stop and ask the user for a safe input form.

Run every SGS, APS, and Auth CLI command in one user and credential-store permission context. On
macOS these CLIs read the user's Keychain. If the execution environment can sandbox Keychain
access, request host or elevated execution before the first PICO CLI command and reuse that same
permission context for the entire workflow. Do not run SGS in a restricted context and diagnose it
with Auth in an elevated context; permission changes do not mean the user's login state changed.

1. Collect only necessary inputs. Choose models, quality, and target face counts from explicit user requirements or this Skill's defined policies. Do not invent available models, capabilities, task types, or task IDs. Derive output format and paths from user requirements and existing workspace conventions; clarify when necessary.
2. Run the selected command with `--json`. Use supported parameters explicitly specified by the user or derived from this Skill's policies. Explicit user requirements take priority; the current CLI and service determine parameter limits.
3. Check the process exit code before interpreting output. Exit `0` yields one JSON object on
   stdout with `ok: true`; nonzero exits yield exactly one safe JSON error object on stderr with
   no additional text.
4. Preserve returned task IDs, normalized statuses, task types, and downloaded paths exactly.
   Never expose or reconstruct signed artifact URLs.
5. Never automatically retry a generation command. Creation has no idempotency key and may consume
   credits. `SUBMISSION_OUTCOME_UNKNOWN` means the service may already have created the task.
6. If a generation command using `--wait` exits nonzero with `data.task_id`, creation succeeded but
   observation was interrupted. Return that task ID to the user, do not resubmit, and advise them
   to wait before querying it again with `get_task` and the known task type.

The CLI owns OAuth injection, gateway signing, local-image upload, endpoint selection, polling,
download validation, and output redaction. Do not reconstruct HTTP or ImageX requests, edit the
installed package, or fall back to a hand-written `curl` request.

## Recover login

If Auth reports a pending login or SGS returns `AUTH_PENDING`, use `pico-auth-cli-row status`
and the public `resume_command` using the same regional CLI. A wait timeout keeps
the pending request. Do not replace it with a forced login or logout, and do not resubmit a
generation automatically after authorization completes. Context mismatch or superseded state
requires checking the current request before continuing.

When an SGS command exits `3` with `code: NOT_LOGGED_IN`, preserve its sanitized error. Do not rerun
the SGS generation command. Inspect `stage` before diagnosing it: `auth_store` means the local
credential read failed and the request was not sent; `auth_inject` means refresh, signing, or header
injection failed and the request was not sent; `backend` means the request reached the service and
was rejected, so preserve `details.backend_code` and `details.log_id` when present.
First establish the credential context with a read-only check:

```bash
pico-auth-cli-row --json status
```

- Run status with the same Keychain-capable host or elevated permission context that will run SGS.
  If it returns `authenticated: false`, tell the user to run `pico-auth-cli-row login` in that same
  context. Do not start the interactive login on their behalf. After the user confirms login
  succeeded, retry a read-only query or download when appropriate; require explicit user
  authorization before resubmitting any generation command because it may consume credits.
- If status returns `authenticated: true` after the failed SGS command ran with restricted or
  different permissions, classify the failure as an execution-context mismatch. Do not run
  `login` or `refresh`. Continue future PICO CLI commands in the Keychain-capable context, but never
  automatically rerun a generation command after changing permissions; require explicit user
  authorization because the original submission outcome may be unclear and a retry may consume
  credits.
- If status returns `authenticated: true` and SGS already used the same credential context, run
  this server-backed diagnostic sequence exactly once:

  ```bash
  pico-auth-cli-row --json refresh
  pico-auth-cli-row --json status
  ```

  If refresh succeeds, do not retry SGS automatically. Report the original sanitized SGS error,
  including its code, message, `details.backend_code`, and `details.log_id` when present, and ask
  the user to send it to the SGS developer because Auth is healthy while SGS still rejected the
  login state.
- If refresh returns `NOT_LOGGED_IN`, tell the user to log in. If it fails for any other reason,
  report both the safe Auth refresh error and the original SGS error. Do not infer server-backed
  login health from `status` alone because it reads local state.

Never ask the user to paste OAuth credentials or device-signing material into chat.

## Handle errors and protect credentials

Use the safe top-level `stage` before interpreting a request failure. Do not describe `auth_store`
or `auth_inject` as a service rejection, and do not describe `backend` as proof that the Keychain is
empty. Preserve backend `details.backend_code` and `details.log_id`; never expose auth material.

| Exit | Response |
| --- | --- |
| `1` | Report a submission-side backend-internal, unknown, protocol, signing, or uncertain-submission failure; never retry a generation request |
| `2` | Correct invalid syntax, enums, mutually exclusive flags, task type, or task ID usage |
| `3` | Follow Recover login; never automatically resubmit a generation command |
| `4`–`9` | Preserve the authentication, credential-store, network, timeout, or cancellation error and its action |
| `10` | Report task failure, quota rejection, access denial, or another SGS business rejection |
| `11` | Report gateway or cross-service deployment/signing failure; do not request an AppKey |
| `12` | Report download, filesystem, overwrite, cleanup, or rollback failure |
| `13` | A `get_task` or `download` query did not return a result. The task is unaffected and may still be processing or already complete; do not resubmit, and continue querying it later with `get_task '<task_id>' --type '<3d\|image>'` |

Treat `recoverable` as error metadata, not permission to repeat a credit-consuming create request.
Distinguish a failed query from a failed generation. Exit `13` `TASK_QUERY_UNAVAILABLE` means only
that this one query attempt failed; the task keeps running on the backend, so never tell the user
the generation is lost or ask them to resubmit — advise waiting and querying the same task ID again.
Exit `1` `BACKEND_INTERNAL_ERROR` instead comes from the generation or submission path; preserve
`details.backend_code` and `details.log_id` when reporting it to the SGS service owner, and do not
attribute it to invalid user input or retry generation. For exit `13`, keep the same
`details.backend_code` and `details.log_id` only if it keeps failing across later queries.
Never print, summarize, persist, or return OAuth credentials, device signatures, gateway signing
material, upload credentials, signed artifact URLs, or credential-bearing commands. Do not ask the
user to paste credentials into chat.

## Task identity

Both commands require one exact `'<task_id>'` and explicit `--type 3d|image`. The services use
different endpoints and task ID spaces, so the CLI cannot infer the type. If prior generation
context does not establish it, ask the user whether the task is `3d` or `image`; never probe both
endpoints.

## Query and monitor

Run one query with:

```bash
pico-sgs-cli-row get_task '<task_id>' --type '<3d|image>' --json
```

On exit `0`, require `ok: true` and interpret the normalized `data.status`:

| Status | Meaning |
| --- | --- |
| `pending` | Accepted but not yet processing |
| `running` | Processing |
| `succeeded` | Terminal success; artifacts may be downloaded |
| `failed` | Terminal failure |

Starting with SGS 0.2.0, generation results and `get_task` use schema v2 by default,
identified by `data.schema_version: 2`.

| Field | v2 contract |
| --- | --- |
| `task_type` | `text_to_image`, `image_to_image`, `text_to_3d`, or `image_to_3d`; `null` if unknown |
| `created_at` | ISO 8601 UTC string, such as `2026-11-23T03:36:52.000Z`; `null` if unavailable |
| `progress` | Percentage from 0 to 100; `null` when unavailable |

Successful tasks report progress 100. Pending tasks without a reported percentage use 0.
A generation accepted without `--wait` has no creation timestamp yet. Do not interpret
`null` as an epoch timestamp or a reported zero percentage.
The existing 3D `process` field retains service-reported progress for compatibility.

Use `--task-schema=legacy` before or after the command only when migrating a consumer that
requires the previous image Unix-second timestamps and numeric task types, or original 3D timestamp/type strings and `process`.
The `ok`/`data` envelope, credit estimates, downloads, and SDK service response types are unchanged.

```bash
pico-sgs-cli-row get_task '<task_id>' --type image --json --task-schema=legacy
```

Preserve useful non-sensitive metadata, but do not expect or reconstruct artifact URLs. A
task-not-found response can also mean the wrong type; ask the user to verify both values instead of
trying the other endpoint automatically.

`get_task` performs one query and has no `--wait` option. When the user explicitly asks to monitor
an existing task, query immediately and then every 10 seconds while it remains `pending` or
`running`. Use the user's deadline, or a bounded `5m` deadline when none is supplied. Do not reset
the deadline after transient errors. Within that read-only polling deadline, retry both exit `6`
`NETWORK_TEMPORARY` and exit `13` `TASK_QUERY_UNAVAILABLE`; stop on terminal status or any
non-recoverable error.

A query failure is not a generation failure. Exit `13` means this one `get_task` attempt did not
return a result, while the task keeps running on the backend and may still finish or already have
succeeded. Never report the task as lost or ask the user to resubmit on exit `13`; instead keep the
task ID and type and query again later with `get_task '<task_id>' --type '<3d|image>'`.

## Download artifacts

Collect an explicit output prefix, then run:

```bash
pico-sgs-cli-row download '<task_id>' --type '<3d|image>' \
  -o '<prefix>' --json
```

The output value is a filename prefix, not a directory or complete final filename:

| Task type | Output names |
| --- | --- |
| 3D | `{prefix}.glb` with the current SGS adapters |
| One image | `{prefix}.{png\|jpeg}` |
| Multiple images | `{prefix}_{index}.{png\|jpeg}` |

The CLI can safely parse compatible 3D format metadata, but current SGS adapters produce GLB.
Do not promise, request, or infer FBX or OBJ output unless the service capability changes.

Only `succeeded` tasks can be downloaded. `pending` or `running` exits `6` without writing an
artifact; `failed` exits `10`.

Existing targets are rejected before artifact fetch. Add `--force` only when the user explicitly
authorizes replacing existing regular files:

```bash
pico-sgs-cli-row download '<task_id>' --type '<3d|image>' \
  -o '<prefix>' --force --json
```

Never use `--force` for a directory or symbolic link. The CLI still rejects non-regular targets.

The optional download `--timeout '<positive-duration>'` controls one shared batch deadline and
defaults to `3m`. The duration requires `ms`, `s`, or `m`. Multi-file downloads are serial and
committed as one batch; on failure, the CLI cleans temporary files and rolls back replacement work
when possible.

## Interpret the download result

On exit `0`, require `ok: true` and return final local files from `data.paths` exactly as produced.
On exit `12`, report the safe download, path, overwrite, network, size-limit, cleanup, or rollback
error without claiming that partial output is valid. On exit `13`, the pre-download status query did
not return a result; the task is unaffected, so do not resubmit — retry the download later or query
the task first with `get_task`.

The CLI owns signed-URL validation, redirects, streaming, the cumulative size limit, naming,
conflict checks, and transactional commit. Do not expose signed artifact URLs or replace the
download command with `curl` or a custom downloader.

## Inspect, repair, and recheck

This section and Deliver a 3D model apply to 3D tasks. For image tasks, use the image sections below.

| Check | Required action |
| --- | --- |
| Files | Verify readability and complete geometry/material loading. Diagnose download or viewer problems and recover existing results first; do not regenerate to recover a download |
| Appearance | Compare front, side, and back views with the request and approved image for missing/extra structure, distortion, and texture defects. Exclude viewer, loading, and lighting issues first |
| Budget | Measure exported geometry under the scene-wide policy in [3d-generation.md](3d-generation.md#model-routing-texture-quality-and-scene-polygon-budget); mark unverified when evidence is insufficient |
| Repair | Prefer local repair over regeneration. With tools and verification, fix clear fragments/spikes, normals, small mesh defects, material links, or reduce geometry while preserving silhouette/details; no approval at every step |
| Recheck | Keep the original and save repairs separately. Preserve design, UVs, materials, rigging, and existing animation. Compare the same view and other angles; recheck loading and counts. Revert ineffective or harmful repairs |

A sharp corner or small connected component alone is not grounds for deletion. Do not use global smoothing to hide local defects or repeat blind repairs. Use available tools; Blender is optional. State capability limits instead of inventing editing/decimation commands or immediately regenerating. Confirm a specific solution for unclear design intent, major redesign, or paid regeneration beyond authorization.

Report normal results briefly. For problems, explain impact, repairs, and remaining uncertainty. Distinguish task success, file usability, visual inspection, and target-environment validation; a screenshot or successful task does not establish all four.

## Deliver a 3D model

1. Open the downloaded model in an available host/native preview or compatible browser viewer; no particular desktop app is required.
2. Use a neutral background and wait for geometry and materials to load. Capture at least one clear screenshot of the complete subject, silhouette, and materials; add useful angles. Do not add titles, provider/model labels, instruction cards, status overlays, or decorative panels.
3. Return the actual-model screenshot with the model file or download entry. Never substitute the reference image. A Web or playable preview may supplement screenshots, never replace them; animation or scene effects need a playable preview or short video.
4. State whether effects are embedded in the model or Web-only. A preview does not authorize public deployment or asset upload. Follow SKILL.md for naming and provider disclosure.

If preview is unavailable, deliver the file, explain why the screenshot remains incomplete, and do not claim visual inspection succeeded.

## Inspect and deliver images

| Check | Required action |
| --- | --- |
| Files | Verify that every reported path opens and decodes as a valid image. Diagnose download or viewer problems and recover existing results first; do not regenerate to recover a download |
| Content | Compare the actual output with the prompt and any approved reference for missing or extra subjects, count, text, composition, and obvious artifacts. Exclude viewer, scaling, and colour-profile issues first |
| Repairs | There is no image-editing command in this CLI. If the output is wrong, report the gap and ask whether the user wants a new authorized generation; do not silently regenerate or edit files into a misleading result |
| Recheck | Reopen the delivered files at full size. Keep the originals and any external edit separate; state which file is the actual CLI output |

Report normal results briefly. For problems, explain impact and remaining uncertainty. Distinguish
task success, file usability, and visual approval; a successful task does not establish the other
two.

## Deliver images

1. Return the downloaded files plus at least one actual-output preview. Use a neutral background and
   the image's natural aspect ratio; do not add titles, provider/model labels, instruction cards,
   status overlays, or decorative panels.
2. Never substitute the reference image or a recreated mock-up for the actual output.
3. State when a preview is a Web-only rendering and whether exact colour or transparency was
   verified. A preview does not authorize public deployment or asset upload.
4. Follow SKILL.md for naming and provider disclosure.

If a preview cannot be rendered, deliver the file, explain why the visual check remains incomplete,
and do not claim visual approval.
