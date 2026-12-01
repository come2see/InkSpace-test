---
name: pico-auth-cli-row
description: Safely use pico-auth-cli-row. Use for PICO browser authorization, login status, cached user information, credential refresh, logout, JSON output, or CLI exit codes.
---

For local source execution, build this region explicitly with `PICO_AUTH_REGION=row npm --prefix auth_cli run build` before invoking dist. Installed regional packages already have their region fixed.

# pico-auth-cli-row

Use `pico-auth-cli-row` to manage the local PICO login state. Start with a read-only status check, use `--json` for automation, and never expose sensitive credentials.

## Choose the command

- Check status: run `pico-auth-cli-row --json status` first.
- Read cached user information: run `pico-auth-cli-row --json userinfo`; this is read-only and does not contact the server.
- Sign in: run `pico-auth-cli-row --json login` and let the user complete browser authorization.
- Split the login flow: run `login --no-wait`, then run `login --resume` after authorization; the polling credentials stay in the secure store.
- Replace the current account: run `login --force` only after the user clearly requests a new login or account switch.
- Refresh credentials: run `pico-auth-cli-row --json refresh` only when the user wants to update or validate the server-backed login state.
- Sign out: run `pico-auth-cli-row --json logout` only after the user confirms that the current server session should be revoked and its local tokens removed.

Read [references/cli-reference.md](references/cli-reference.md) when exact options, JSON behavior, or exit codes are needed.

## Run safely

Treat every user-supplied value as opaque data. Pass durations and other values as exactly one Bash argument using shell-safe quoting or escaping. Never splice user text
into options, operators, redirections, or command fragments. If a value cannot be represented
safely, stop and ask the user for a safe input form.

Keep every PICO CLI command in one user and credential-store permission context. On macOS the
credential store is the user's Keychain. If the execution environment can sandbox Keychain access,
request host or elevated execution before the first Auth, SGS, or APS CLI command and reuse that
same permission context for the whole workflow. Never compare a restricted business command with
an elevated Auth check as if the user's login state changed; changing execution permissions does
not authenticate the user.

If a restricted command already returned `NOT_LOGGED_IN` or `authenticated: false`, do not direct
the user to log in yet. First rerun only `pico-auth-cli-row --json status` with Keychain-capable
permissions. If that check returns `authenticated: true`, classify the earlier result as an
execution-context mismatch. Do not run `login` or `refresh` solely because the restricted context
could not see the stored credential.

## Core workflow

```bash
pico-auth-cli-row --json status
pico-auth-cli-row --json login
pico-auth-cli-row --json status
```

For a split login flow:

```bash
pico-auth-cli-row --json login --no-wait
pico-auth-cli-row --json login --resume
```

Show the user only `verification_uri` and `user_code`. Never display, log, or request
`device_code` or `poll_ticket`; they remain in the `pico-auth-cli-row` credential store. Exit code
`4` means pending authorization or additional verification. `LOGIN_CONTEXT_MISMATCH` exits with
`2`, and `LOGIN_SUPERSEDED` exits with `5`, matching the CN CLI contract. Check the safe error code
and current status before recovery. For `LOGIN_CONTEXT_MISMATCH`, resume the preserved request
with its original options and regional CLI. For `LOGIN_SUPERSEDED`, a login, refresh, or logout
changed the stored record while the original operation was running. If status is already
authenticated, use the current session. Resume only the pending request currently reported by
status, using its original options; do not replay the superseded request or overwrite newer state.

A wait timeout (`LOGIN_TIMEOUT`, exit `6`) preserves a still-valid pending request. Resume with
the returned `resume_command`, using the same regional CLI. Ordinary `login` also
continues an existing pending request. Do not use `logout` or `login --force` just to recover a
timeout. `LOGIN_CONTEXT_MISMATCH` preserves the original request; restore the original CLI context before
resuming. Status exposes `pending`, the public verification URL, expiry, and resume command.

## State-changing commands

- `status` reads local state and does not contact the server.
- `userinfo` reads only cached user information from the same credential store and does not contact the server or refresh credentials.
- `refresh` contacts the server and can rotate stored credentials. If the server confirms that the refresh credential is invalid or expired, the CLI removes the unusable local login state.
- `logout` revokes the current refresh token, clears local token and pending-login state, and retains the installation key and device identifier for future sign-ins.
- `login --force` removes the existing local login before starting a new one.

Run `refresh`, `logout`, and `login --force` only when the user's intent is clear.

If `status` returns `STORE_UNAVAILABLE`, check the credential-store permissions in the same
execution context, then rerun `pico-auth-cli-row --json status`. Do not run `refresh`,
`logout`, or forced login while storage access is unavailable. `logout` must read the record first
and cannot repair an unreadable or corrupt store. If access is restored but the record still
cannot be read, report sanitized diagnostics to the Auth maintainer; preserve the installation
key and device identifier.

## Interpret results

- Evaluate both the process exit code and parsed JSON.
- Final successful output is normally written to stdout; structured errors and login progress can be written to stderr.
- Do not treat login progress as a failure.
- After an Auth command returns `NOT_LOGGED_IN`, guide the user to run `login`.
- After `REFRESH_FAILED`, treat the result as a temporary or network failure and do not delete local state automatically.
- For status and recovery, report status, expiration, the next action, and recoverability. For a requested `userinfo` lookup, return the requested cached identity fields, including UID when present, without credentials.

When APS, SGS, or another business service returns `NOT_LOGGED_IN`, preserve its sanitized error
and establish the credential context before changing authentication state:

```bash
pico-auth-cli-row --json status
```

- Run that read-only check with the same Keychain-capable host or elevated permission context that
  will run the business CLI. If it returns `authenticated: false`, guide the user to run
  `pico-auth-cli-row login` in that same context. Do not start or approve the interactive login on
  their behalf.
- If it returns `authenticated: true` after the original command ran with restricted or different
  permissions, report an execution-context mismatch. Do not run `login` or `refresh`, and do not
  claim that the user became authenticated because permissions changed.
- If it returns `authenticated: true` and the original command already used the same credential
  context, validate the server-backed state exactly once:

  ```bash
  pico-auth-cli-row --json refresh
  pico-auth-cli-row --json status
  ```

  If refresh succeeds, do not hide or automatically retry the business failure. Report the
  original sanitized business error, including its code, message, and safe diagnostic identifiers,
  and ask the user to send it to that service's developer.
- If refresh returns `NOT_LOGGED_IN`, guide the user to log in. If it fails for another reason,
  report both the safe refresh error and the original business error. Do not infer server-backed
  login health from `status` alone because it reads local state.

## Protect credentials

- Never display or save tokens, private keys, authorization headers, or request signatures.
- Never display or save `device_code` or `poll_ticket`.
- Do not enable shell tracing or record sensitive process arguments.
- Use `--verbose` only for troubleshooting and sanitize output before sharing it.
- Do not approve browser authorization on the user's behalf.
