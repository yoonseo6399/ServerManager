# sm-agent: agent CLI (v1)

[Discord collaboration](DISCORD_COLLABORATION.md) uses separate, finite or explicitly non-expiring credentials with explicit channel grants. The diagnostic setup below grants no Discord access.

`sm-agent` lets an automated agent read ServerManager status with a **separate machine identity**, issued by an owner.
The human web/passkey flow is unchanged: agent tokens cannot reach any human endpoint, and session cookies are never accepted on agent endpoints.

[Host-local administration](LOCAL_ADMIN.md) requires an explicitly enabled, same-UID Unix socket. No HTTP token grants local management rights.

## Safety model

| Property | v1 behavior |
|---|---|
| Default | Off. The server must run with `SERVER_MANAGER_AGENT_API_ENABLED=true`, otherwise every agent call returns `503 agent_api_disabled`. |
| Issuer | Owners only, with CSRF and a passkey check within the last 5 minutes (`POST /api/admin/agent-credentials`). |
| Lifetime | 5 to 1440 minutes (default 60). At most 40 active credentials (20 up to beta.70). |
| Scopes | `instances:read` (default), `runners:read`, `logs:read`, `import:plan` (dry run). These diagnostic scopes cannot send messages or modify servers. |
| Allow-lists | Explicit server and runner ids. Effective access = allow-list ∩ the issuing owner's *current* access. Unknown and non-permitted ids get the same `403 instance_not_permitted`. |
| Revocation | `DELETE /api/admin/agent-credentials/{id}`, `POST .../revoke-all {"confirm":true}`. A credential is also invalidated if its issuing owner is disabled or demoted, or their session epoch changes (for example "revoke all sessions" or passkey removal). |
| Storage | Only SHA-256 hashes, in `security/agent-cli/credentials.json` (0600). The token is shown once at issuance. |
| Audit | Every agent request, including failures, goes to `security/audit.jsonl` with actor `agent:<credential id>`, method, path and status. Query strings, bodies and tokens are not logged. Issuing and revoking are audited with the owner as actor. |
| Rate limits | 120 req/min per credential; 20 failed authentications/min per client. |
| Not present | Starting, stopping, console commands, file read/write, shell, uploads, imports, runner assignment, account changes. |

Log lines pass through a best-effort redactor (IPs, e-mail addresses, `password=`/`token=`-style values, bearer/JWT/long secrets, home-directory user names). Console *input* lines are never returned. Treat `logs:read` as sensitive anyway.

## Issuing (owner, web UI)

1. Run the manager with `SERVER_MANAGER_AGENT_API_ENABLED=true`. Without it the panel only shows a notice; revoking still works.
2. Open **AI 비서·에이전트 → 에이전트 CLI 자격 증명**.
3. Pick a runner under **진단 프리셋**. This selects that runner plus the servers assigned to or allowed on it, with read-only `instances:read` + `runners:read`, a 30-minute lifetime and the name "`<runner> 진단`". Adjust if needed; `logs:read` is never preselected.
4. Click **패스키 확인 후 발급**. If the last passkey check is older than 5 minutes, the browser asks for the passkey again and then retries.
5. The token appears **once**. On the agent's computer, save it to a private file, then click **저장했습니다 · 닫기**. It cannot be shown again.

```sh
mkdir -p ~/.config/sm-agent && umask 077
cat > ~/.config/sm-agent/token      # paste, Enter, Ctrl-D
chmod 600 ~/.config/sm-agent/token
```

Never put the token in a chat, issue, log, command argument, environment variable value, or URL. Hand the agent only the **file path** (`SM_AGENT_TOKEN_FILE`), or pipe the file into `--token-stdin`. If the copy button was used, clear the clipboard afterwards.

Revoke in the same list (**폐기**, or **사용 중인 자격 증명 모두 폐기**). Revocation takes effect on the next request. Disabling the owner, changing the owner's role, or "내 모든 세션 종료" also invalidates every token that owner issued.

The same actions are available as owner-session JSON endpoints (`GET/POST /api/admin/agent-credentials`, `DELETE /api/admin/agent-credentials/{id}`, `POST /api/admin/agent-credentials/revoke-all`), with the same CSRF, owner and passkey rules.

## Runner diagnostics (`runners:read`)

`runners list` / `runners status <id>` return, per allow-listed runner:

| Field | Meaning |
|---|---|
| `online`, `lastSeen` | Live control connection; `lastSeen` is the last heartbeat (null while offline: the manager keeps heartbeats only for connected runners) |
| `version`, `platform`, `enabled` | Reported runner build |
| `allowedInstanceIds`, `assignedInstances[{id,state,running}]` | Only servers that are also on the credential's server allow-list |
| `relay` | Last direct-relay report, or `null` if the runner has not sent one: `mode`, `consent`, `reportedAt`, `bindOk`, `hostActive`, `hub{gameListening,secureListening,connectedAgents,streams,lastBindError,rejects}`, `links[{relay,state,reason,streams,connectedAt}]` |

Peer relay runners outside the allow-list appear as `"relay":"other"`. Free-text reasons go through the log redactor, so IPs and host names become `[IP]`. No routes, secrets, addresses, account data or raw logs are included.

## Using

```sh
export SM_AGENT_URL=https://manager.example.com   # http is allowed only for loopback
export SM_AGENT_TOKEN_FILE=~/.config/sm-agent/token
scripts/sm-agent whoami
scripts/sm-agent instances list
scripts/sm-agent instances status <id>
scripts/sm-agent runners list
scripts/sm-agent runners status <runner id>
scripts/sm-agent logs <id> --limit 100 [--after <cursor>]
scripts/sm-agent import plan --zip ./server.zip --name "New server" --loader NeoForge \
    --minecraft 1.21.1 --loader-version 21.1.77 [--runner <id>] [--port 25570] [--memory 4096]
```

`--token-stdin` reads the token from standard input instead. `--token`/`--token=...` is refused, so the token never ends up in argv or shell history. The CLI refuses token files that are group- or world-accessible, or symlinks. Redirects are not followed.

`scripts/sm-agent` runs `java -jar <bootJar> agent ...`. Set `SM_AGENT_JAR` to point at a specific jar.

### Output and exit codes

Every run prints exactly one JSON object on stdout: `{"ok":true,"data":...}` or `{"ok":false,"error":{"code","message","status"}}`.

| Exit | Meaning |
|---|---|
| 0 | OK |
| 2 | Usage error, insecure URL, token in argv, bad token file |
| 3 | Authentication failed: `invalid_token`, `expired`, `revoked`, `credential_owner_changed` |
| 4 | Forbidden: `missing_scope`, `instance_not_permitted`, `runner_not_permitted` |
| 5 | Not found |
| 6 | Invalid request, or an import plan whose checks failed (`data.ok=false`) |
| 7 | Server unreachable or agent API disabled |
| 8 | Rate limited |
| 1 | Other client error |

### Import plan (dry run)

The CLI inspects the ZIP **locally** with the same validator the server import uses: entry paths, duplicates, sizes, server root. Nothing is extracted or executed. Only a summary is sent to `POST /api/agent/v1/import-plan`. The server checks the name, that no existing server already has that name, the loader/version, the port, memory, and that the runner is allow-listed and online, then returns `executed:false`, `overwritesExisting:false`, `autoStart:false` and the approvals an owner still has to perform in the web UI. A runner outside the allow-list is a hard `403`.

Actually performing the import, allowing the runner for the new server, assigning it and starting it all stay human, passkey-gated web actions in v1.

## Handing the CLI to a diagnostic agent (no secrets in the prompt)

Give the agent only this, with the token file prepared by the owner as above:

```text
You have read-only ServerManager access through sm-agent. Every command prints one JSON object; check "ok" and the exit code.
Environment is preset: SM_AGENT_URL=<manager https URL>, SM_AGENT_TOKEN_FILE=<path>. Never print, copy or move the token file.
  scripts/sm-agent whoami                       # scopes, allowed runner/server ids, expiry
  scripts/sm-agent runners status <runner id>   # online, version, lastSeen, assignedInstances, relay
  scripts/sm-agent instances status <server id> # state, running, port, runner
Exit 3 = token expired/revoked (ask the owner for a new one), 4 = outside your allow-list, 7 = manager unreachable or agent API off.
You cannot start, stop, restart, run console commands, edit files, install, scan networks or run remote commands; ask a human.
```

## Isolated end-to-end test

`scripts/test-agent-cli-live.sh` (needs Node/npm for Playwright and a built bootJar that includes the frontend) starts a disposable HTTPS manager on `localhost:8797` (`SM_AGENT_E2E_PORT`; `--together a.spec.ts b.spec.ts` runs each spec in its own fixture at the same time) under `/tmp/servermanager-agent-cli.*`. The test then:

- registers an owner with a CDP virtual WebAuthn authenticator;
- pairs a real runner process named "Edward" plus an offline "Other runner";
- issues a token through the UI (forcing one 428 so the real passkey re-check and retry run);
- calls `scripts/sm-agent` for allowed and cross-runner/cross-server/scope requests, session-cookie and human-endpoint misuse;
- revokes the token in the UI and waits out a 5-minute token;
- scans the whole fixture for token secrets.
