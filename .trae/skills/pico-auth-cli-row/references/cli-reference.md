# pico-auth-cli-row Reference

This reference covers only the public `pico-auth-cli-row` command-line workflow.

## Global options

| Option | Meaning |
| --- | --- |
| `--json` | Emit machine-readable JSON; prefer this for automation |
| `--verbose` | Emit additional diagnostics; use only for troubleshooting |
| `--help`, `-h` | Show help |
| `--version`, `-v` | Show the installed CLI version |

Place global options before the subcommand for consistency:

```bash
pico-auth-cli-row --json status
```

## `status`

```bash
pico-auth-cli-row --json status
```

This command reads local state only. It does not contact the server or refresh credentials.

Common fields include `ok`, `status`, `authenticated`, `expires_at`, and `reason`. A locally valid status does not prove that the server has not revoked the credentials early.

## `userinfo`

```bash
pico-auth-cli-row --json userinfo
```

This command returns the cached `identity` object from the local credential store. It does not
contact the server or refresh credentials. The command exits with code `3` and `NOT_LOGGED_IN`
when no valid local login exists. It never returns tokens, private keys, polling credentials, or
request signatures.

## `login`

```bash
pico-auth-cli-row --json login
pico-auth-cli-row --json login --timeout 120s
```

- `--timeout <duration>` sets the authorization wait time and accepts `ms`, `s`, or `m` units.
- A valid existing login is preserved unless `--force` is used.
- `--force` removes existing local state and must only be used for an explicit new login or account switch.

Split flow:

```bash
pico-auth-cli-row --json login --no-wait
pico-auth-cli-row --json login --resume
```

The first command returns only the user-facing `user_code`, `verification_uri`, and `expires_at`.
Polling credentials remain in the secure store and are never passed to the resume command. Exit code
`4` with a `pending` status means the user has not completed authorization yet.

A wait timeout (`LOGIN_TIMEOUT`, exit `6`) preserves a still-valid pending request. Resume with
the returned `resume_command`, using the same regional CLI. Ordinary `login` also
continues an existing pending request. Do not use `logout` or `login --force` just to recover a
timeout. `LOGIN_CONTEXT_MISMATCH` preserves the original request; restore the original CLI context before
resuming. Status exposes `pending`, the public verification URL, expiry, and resume command.

## `refresh`

```bash
pico-auth-cli-row --json refresh
```

This command contacts the server and can rotate stored credentials.

- Success saves the refreshed login state.
- `NOT_LOGGED_IN` with exit code `3` means a new login is required.
- A server-confirmed invalid or expired refresh credential removes the unusable local state.
- `REFRESH_FAILED` with exit code `6` represents a temporary, network, or unrecognized refresh failure and preserves local state.

Do not add shell timing output when another process expects pure JSON.

## `logout`

```bash
pico-auth-cli-row --json logout
```

This command revokes the current refresh token on the account service, clears local token and
pending-login state, and retains the installation key and device identifier for future sign-ins.
Confirm the user's intent before running it.

## End-to-end verification

Run this sequence only when the user explicitly requests a full login and logout check:

```bash
pico-auth-cli-row --json status
pico-auth-cli-row --json login
pico-auth-cli-row --json status
pico-auth-cli-row --json refresh
pico-auth-cli-row --json logout
pico-auth-cli-row --json status
```

## JSON streams

- Final successful results are written to stdout.
- Structured errors are written to stderr.
- Interactive login progress can also be written to stderr before the final result.
- Parse stdout and stderr separately, then use the process exit code to determine the outcome.
- Do not classify every stderr object as a failure.

## Exit codes

| Code | Meaning | Recommended action |
| ---: | --- | --- |
| `0` | Success | Parse the result |
| `1` | Unknown failure | Report sanitized diagnostics |
| `2` | Invalid arguments or `LOGIN_CONTEXT_MISMATCH` | Correct arguments; for context mismatch, resume the preserved request with its original region and PPE options |
| `3` | Not logged in or login state unavailable | Run `login` |
| `4` | Authorization pending or additional verification | Complete authorization or account verification, then resume with the same regional CLI |
| `5` | Login flow or credentials expired, or `LOGIN_SUPERSEDED` | For expiry, start a new login; for a superseded operation, check status, use the current authenticated session, or resume only the currently stored pending request with its original options; preserve newer state |
| `6` | Network, timeout, or temporary service failure | Check connectivity; for `LOGIN_TIMEOUT`, preserve valid pending state and use the returned resume command |
| `7` | Local credential storage unavailable | Check local access, then rerun `status`; do not refresh, logout, or force login while the store is unavailable |
| `8` | Authorization declined or `AUTH_REQUEST_REJECTED` / `REFRESH_REJECTED` | For denial, let the user decide; for rejection, check the clock and Auth configuration before retrying |

## Safety

- Treat every user-supplied duration and other value as opaque data. Pass each value as exactly one Bash argument using shell-safe quoting or escaping; never splice it into
  options, operators, redirections, or command fragments.
- If a value cannot be represented safely, stop and ask the user for a safe input form.
- Never display or save tokens, private keys, authorization headers, or request signatures.
- Do not enable shell tracing around authentication commands.
- Never display, log, or request `device_code` or `poll_ticket`; both are sensitive polling
  credentials retained by the CLI.
- Do not approve browser authorization for the user.
- For login status and recovery, report status, expiration, the next action, and recoverability. For a requested `userinfo` lookup, return the requested cached identity fields, including UID when present, without credentials.
