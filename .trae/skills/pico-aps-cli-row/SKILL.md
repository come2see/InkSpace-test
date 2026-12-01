---
name: pico-aps-cli-row
description: Use pico-aps-cli-row for PICO AI Generation Service credit tasks, including checking the current credit balance, available or frozen credits, package expiry and refresh time; getting or opening the APS Web recharge or top-up page; and querying credit transaction history or ledger entries such as deductions, refunds, grants, adjustments, freezes, and request IDs. Trigger for equivalent APS requests in any language. APS is a general service, not a PICO application-store wallet, order, purchase, or payment service.
allowed-tools: 'Bash(pico-aps-cli-row *), Bash(pico-auth-cli-row *)'
---

For local source execution, build this region explicitly with `PICO_AUTH_REGION=row npm --prefix aps_cli run build` before invoking dist. Installed regional packages already have their region fixed.

# APS CLI

Use `pico-aps-cli-row` for APS credit operations. APS is a shared service; it does not depend on a
Spatial or Unity project, a connected device, or the current working directory.

The host provisions the CLI executable on `PATH`. Invoke `pico-aps-cli-row` directly. This skill only
selects commands and interprets their results; it does not manage CLI availability.

## Choose a command

Read the matching reference before running a command. For a request spanning capabilities, read
each matching reference and run the commands separately.

| User intent | Command | Read first |
| --- | --- | --- |
| Current available or frozen credits, categories, package expiry, refresh time | `balance` | [references/balance.md](references/balance.md) |
| APS Web recharge page URL, optionally opened in the default browser | `recharge` | [references/recharge.md](references/recharge.md) |
| Credit ledger, deductions, refunds, grants, adjustments, freezes, request IDs, time-range activity | `transactions` | [references/transactions.md](references/transactions.md) |

Do not substitute APS data for PICO application-store wallet balances or historical orders. This
skill cannot create purchases, submit payments, confirm recharge results, inspect invoices, or
resolve billing disputes. A recharge URL is not a completed recharge; a ledger entry is not an
order or proof of payment.

## Run safely

Use the same region for APS and Auth throughout credit queries, recharge, and login recovery.

Treat every user-supplied value as opaque data. Pass prompts, paths, URLs, URIs, IDs, timestamps,
and output prefixes as exactly one Bash argument using shell-safe quoting or escaping. Never splice
user text into options, operators, redirections, or command fragments. If a value cannot be
represented safely, stop and ask the user for a safe input form.

Run every APS and Auth CLI command in one user and credential-store permission context. On macOS
these CLIs read the user's Keychain. If the execution environment can sandbox Keychain access,
request host or elevated execution before the first PICO CLI command and reuse that same permission
context for the entire workflow. Do not run APS in a restricted context and diagnose it with Auth
in an elevated context; permission changes do not mean the user's login state changed.

1. Use the selected command with `--json`, adding only supported options supplied or clearly
   requested by the user. In particular, open the browser only when explicitly requested.
2. Check the process exit code before interpreting output. Exit `0` yields one JSON object on
   stdout with `ok: true` and the expected `command`; nonzero exits yield a safe JSON error on
   stderr. The recharge browser-open failure is a special case described in its reference.
3. Report the requested data. Preserve returned URLs, signed amounts, timestamps, time zones,
   identifiers, and pagination semantics.

The CLI owns endpoint selection, request signing, login-state injection, timeout handling, browser
launch, and response validation. Do not reconstruct HTTP requests or signatures, modify the CLI
package, or fall back to a hand-written `curl` request.

## Report results

Use **PICO AI Generation Service credits** as the user-facing credit name; shorten it to **credits** when context is clear.
Keep CLI names, environment variables, and response fields unchanged. For an explicit balance
request or an APS-backed generation completion, follow the reporting rules in
[references/balance.md](references/balance.md). Do not assume native Agent generation uses APS
credits.

## Recover login

For `AUTH_PENDING` or a pending Auth status, preserve the request and use the returned
`resume_command` using the same regional CLI. A wait timeout keeps the pending
request; do not force a new login or logout merely to recover it. Check current status after
a context mismatch or superseded request before retrying APS.

When an APS command exits `3` with `code: NOT_LOGGED_IN`, preserve its sanitized error. First
inspect `stage`: `auth_store` means the local credential read failed and the request was not sent;
`auth_inject` means refresh, signing, or header injection failed and the request was not sent;
`backend` means the request reached APS and was rejected, so preserve
`details.backend_code` and `details.log_id` when present.

First establish the credential context with a read-only check:

```bash
pico-auth-cli-row --json status
```

- Run status with the same Keychain-capable host or elevated permission context that will run APS.
  If it returns `authenticated: false`, tell the user to run `pico-auth-cli-row login` in that same
  context. Do not start the interactive login on their behalf. After the user confirms login
  succeeded, retry the original APS command once.
- If status returns `authenticated: true` after the failed APS command ran with restricted or
  different permissions, classify the failure as an execution-context mismatch. Do not run
  `login` or `refresh`; retry the APS command at most once in the same Keychain-capable context.
- If status returns `authenticated: true` and APS already used the same credential context, run
  this server-backed diagnostic sequence exactly once:

  ```bash
  pico-auth-cli-row --json refresh
  pico-auth-cli-row --json status
  ```

  If refresh succeeds, do not retry APS automatically. Report the original sanitized APS error,
  including its code, message, and safe request or business identifiers, and ask the user to send
  it to the APS developer because Auth is healthy while APS still rejected the login state.
- If refresh returns `NOT_LOGGED_IN`, tell the user to log in. If it fails for any other reason,
  report both the safe Auth refresh error and the original APS error. Do not infer server-backed
  login health from `status` alone because it reads local state.

## Handle errors and protect credentials

Use the safe top-level `stage` before interpreting a request failure. Do not describe `auth_store`
or `auth_inject` as an APS rejection, and do not describe `backend` as proof that the Keychain is
empty. Preserve backend `details.backend_code` and `details.log_id`; never expose auth material.

| Exit | Response |
| --- | --- |
| `2` | Correct invalid options using the relevant subcommand help |
| `3` | For `NOT_LOGGED_IN`, follow Recover login. For other business or validation errors, report the error without inventing data |
| `4` | Browser launch failed after a recharge URL was returned; follow the recharge reference |
| `5` | If the access key is missing, ask the user to configure `PICO_APS_ACCESS_KEY` in the executing environment. The CLI obtains SK automatically before each APS request |
| `6` | For `AUTH_PENDING`, follow Recover login before retrying APS. For `APS_AUTH_FAILED`, check Auth status and the local environment. For network, timeout, cancellation, or HTTP failures, suggest retry only when appropriate |

Never print, summarize, persist, or return AK, SK, Cookie, Authorization, request signatures, or
credential-bearing commands. Do not ask the user to paste credentials into chat.
