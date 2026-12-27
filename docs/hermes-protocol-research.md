# Hermes backend protocol — research notes

Source: `NousResearch/hermes-agent`, tags `v0.22.0` to `v0.23.4`. Paths below are relative to that repo.

**Supported versions:** Kyllene supports **Hermes Agent v0.22.0 to v0.23.4** (0.22.x and 0.23.x). Take JSON-RPC
shapes from those tags, not from `main`. On an older gateway the app still connects, and the connection check,
the Connect screen and Settings say to run `hermes update`. It reads the version from `/api/status` `version`
(the leading `major.minor.patch`). It never uses `release_date`, which is `2026.9.24` on every one of these tags.

Fall back only for versions inside that window, and for legacy versus session authority (section 3). Don't keep
fallbacks for gateways older than v0.22.0.

Hermes exposes **two** client-facing servers. They are separate processes.

| | Dashboard server (`hermes dashboard`) | Gateway API server (`hermes gateway`) |
|---|---|---|
| Default port | 9119 | 8642 |
| Who uses it | Official Desktop app ("Remote gateway"), dashboard `/chat` | Open WebUI, OpenAI-compatible tools, iOS companion apps |
| Transport | REST + **JSON-RPC over WebSocket `/api/ws`** | REST + SSE |
| Auth | Password login / OAuth (cookies) or native PKCE (bearer) → WS ticket | Static `Authorization: Bearer <API_SERVER_KEY>` |
| Surface | 265 RPC methods, 79 events, 16 server→client requests (v0.23.4) | ~45 REST routes |
| Code | `hermes_cli/web_server*.py`, `hermes_cli/dashboard_auth/`, `tui_gateway/` | `gateway/platforms/api_server*.py` |
| Spec | **`apps/shared/src/gateway-contract.openrpc.json`** (generated, machine-readable) | `website/docs/user-guide/features/api-server.md` (partial) |

**Decision: target the dashboard server first** ("remote gateway" in Desktop terms). It's what the
official client uses, has the full feature set (approvals, clarify, sessions, profiles, cron, voice,
config), and ships a generated OpenRPC contract we can codegen Kotlin models from. The gateway API
server is a possible later "lite" mode (single static key, simpler).

---

## 1. Dashboard server ("remote gateway")

Docs: `website/docs/user-guide/features/web-dashboard.md` (§ "Connecting Hermes Desktop to a remote
backend", § Authentication), `website/docs/user-guide/multi-connection-desktop.md`,
`website/docs/guides/desktop-native-signin.md`.
Reference client: `apps/desktop/electron/connection-config.ts`, `apps/shared/` (`JsonRpcGatewayClient`).

### Server setup the user must do
```
hermes dashboard --host 0.0.0.0 --port 9119 --no-open   # + username/password provider configured
```
- Non-loopback bind **requires** an auth provider (fails closed otherwise).
- DNS-rebinding guard: the URL the client uses must match the Host the server bound to.
- Probe: `GET /api/status` (public) → check `auth_required`, `auth_providers` (`"basic"` = password).

### Auth flows
1. **Discovery** — `GET /api/status`, `GET /api/auth/providers` (public).
2. **Password login** — `POST /auth/password-login` `{provider, username, password}` → sets cookies
   `hermes_session_at` (~15 min) + `hermes_session_rt` (24 h rotating, reuse-detected). Over https the names are
   prefixed: `__Host-`, or `__Secure-` (with `Path=<prefix>`) behind a proxy that sends `X-Forwarded-Prefix`.
   Since hermes-agent 0.23.2 the gateway reads only that one name over https; plain http reads every form. Expired AT + live RT is rotated transparently on the next authed request.
   429 = rate limited, 401 = bad creds.
3. **Native OAuth (RFC 8252 + PKCE S256)** — `GET /auth/native/authorize?provider&code_challenge&code_challenge_method=S256&redirect_uri&state`
   in the system browser (Custom Tab); `redirect_uri` **must be a loopback IP literal**
   (`http://127.0.0.1:<port>/...`, `localhost` rejected) → app runs a tiny loopback listener →
   `POST /auth/native/token {code, code_verifier}` → `{access_token, refresh_token, token_type:"Bearer", expires_at, provider, user_id}`;
   `POST /auth/native/refresh {refresh_token, provider}` (401 `session_expired` → re-login).
   Advertised via `auth_flows` containing `native_pkce`.
4. **Legacy token mode** — REST header `X-Hermes-Session-Token`, WS `?token=`.
5. **WS ticket** — `POST /api/auth/ws-ticket` (authed) → `{ticket, ttl_seconds: 30}`, single-use, one per WS.

### WebSocket `/api/ws`
- Subprotocols: `Sec-WebSocket-Protocol: hermes-gateway-v1, hermes-gateway-ticket.<ticket>` (or `?ticket=`).
- Close codes: **4401** ticket didn't authenticate, **4403** request guard (Host/peer mismatch).
- Framing: newline-delimited **JSON-RPC 2.0**, peer-to-peer (`tui_gateway/ws.py`, `tui_gateway/AGENTS.md`):
  - client → server: method calls
  - server → client: `event` notifications
  - server → client: **requests** with ids `srq-<n>`; the agent thread blocks until we reply with a
    JSON-RPC response carrying the same id.
- Handshake: server sends `gateway.ready` → client sends `client.capabilities {server_requests: true}`
  (otherwise server requests fail fast).
- `gateway.ready` always carries `heartbeat: true`. Clients send `gateway.ping` about every 15 s. `tui_gateway/ws.py`
  answers it in the read loop, so a ping still gets an answer while a handler blocks.
- Reconnect: `session.resume` / `session.events.since` replay events and re-send still-open requests.

### RPC surface (v0.23.4: 265 methods in `tui_gateway/contracts`; v0.22.0: 257)
MVP-relevant:
- `session.create | list | resume | history | title | interrupt | steer | delete | archive | branch | usage | status | most_recent | close`
- `prompt.submit {session_id, text, ...}` (+ `prompt.background`, `prompt.btw`)
- `image.attach_bytes {session_id, content_base64, filename, ext}`, `file.attach`, `pdf.attach`
- `approval.respond | pending`, `request.answer`, `clarify.lock`
- `model.options`, `profiles.list`, `config.get`, `commands.catalog`, `complete.slash`, `slash.exec`
Later: `cron.manage`, `skills.manage`, `tools.*`, `toolsets.list`, `mcp.*`, `voice.*`, `subagent.*`,
`process.*`, `rollback.*`, `projects.*`, `insights.get`, `usage.bars`, `vault.*`, `connectors.*`.

Events (79 on v0.23.4), MVP-relevant: `message.start | delta | interim | complete`, `reasoning.delta`,
`thinking.delta`, `reasoning.available`, `tool.start | generating | complete | output_risk`,
`approval.cancelled`, `request.cancel`, `session.info | title | usage`, `sessions.changed`,
`status.update`, `notice`, `error`, `todo.updated`, `subagent.*`, `notification.show | clear`.

Server→client requests: **`approval`** (`{session_id, request_id, command, description, choices[], allow_permanent, allow_session, smart_denied, tool_name}` → `{choice: once|session|always|deny, all?}`),
**`clarify`** (1–5 questions → answers), **`sudo`**, **`secret`** (masked input), `vault.*`,
desktop-only ones (`preview.*`, `terminal.read`, `window.read`, `tour`) → reply "unsupported".

Kyllene can present one open-ended `clarify` question as a feedback card. For example, send
the following question without choices, keeping the line breaks.

```text
[Review v1] Travel guide
1. Shorten the introduction
2. Add the rail map
```

Use a title and one to five consecutively numbered items, each up to 160 characters.
A person picks Approve, Change or Skip for each item and can add notes. Submit sends
one text answer to that clarification, with quoted labels and notes. These choices
give feedback only and never authorize execution. Other clients can show the same
question as text. Ask a new question with a fresh request ID for the next round.

Key schemas: `PromptSubmitParams`, `MessageCompletePayload` (`text, usage, status, reasoning, warning, ...`),
`ToolStartPayload` (`tool_id, name, context, args, args_text, preview, labels`), `SessionCreateParams`,
`SessionResumeParams` (`lazy, defer_history, omit_messages, inline_images, ...`).

Stored history may include `display_reasoning` and `display_commentary` (Hermes
`agent/history_commentary.py`). Show projected reasoning in the folded Reasoning panel
and projected commentary in the transcript. When `display_reasoning` is absent,
use legacy `reasoning` with whole-line copies of public commentary removed. Live
`message.interim` stays reply text because the payload has only `text` and
`already_streamed`. When saved steps fold into a live reply, omit commentary blocks
that are already in the live text.

**Codegen:** `components.schemas` is JSON Schema → generate `@Serializable` Kotlin classes rather than
hand-writing ~1 MB of contract. Regenerate when bumping supported Hermes version.

---

## 1b. Session authority (gateway-hosted dashboard)

When `hermes gateway` hosts the dashboard itself (the Webapp listener, `gateway/run_api.py`), `/api/ws` goes to
`gateway.session_controls.AuthorityConnection` instead of the `tui_gateway` dispatch. `gateway.ready` then carries
`session_authority: true`. Plain `hermes dashboard` has no authority, so it always takes the legacy path.

| Tag | Session authority | Canonical methods | Methods in its handler table (plus `groups.*`) |
|---|---|---|---|
| v0.22.0 | no | none | none |
| v0.22.1 | yes | 41 | 84 |
| v0.22.2 | no | none | none |
| v0.22.3 to v0.22.4 | yes | 48 | 102 |
| v0.22.5 to v0.22.6 | yes | 48 | 104 |
| v0.22.7 | yes | 48 | 105 |
| v0.23.0 | yes | 49 | 107 |
| v0.23.1 | yes | 53 | 111 |
| v0.23.2 | yes | 54 | 115 |
| v0.23.3 to v0.23.4 | yes | 54 | 116 |

- Requests are checked against `tui_gateway/contracts/canonical_sessions.py`, a closed set of keys: an unknown key
  is `4001 invalid_params`.
- A method that isn't in the handler table goes to the legacy dispatch instead (`tui_gateway/ws.py`
  `_dispatch_request`, `tui_gateway/ws_legacy_fallback.py`), for an interactive grant, unless it is in the
  `session.`, `prompt.` or `message.` namespaces (outside the allowed list) or process-global. So `projects.*`,
  `pet.*`, `profiles.get_asset` and `profiles.describe` are served on every authority tag. What is still refused
  answers `-32601` with `data.reason: "unknown_method"`, and clients use that code for fallbacks: on v0.23.4,
  `agents.list` and `session.activate`, `archive`, `branch`, `branch_stored`, `branch_whole`, `close`, `compress`,
  `cwd.set`, `delete`, `set_hidden`, `status`, `title`, `undo`, `usage` and `workspace.move`. On v0.22.1 it also
  covers `session.control` (only `session.control.read` is served), `session.history` and `message.react`.
  `session.account_usage` arrives in v0.23.2.
- Where a remote client reaches it: v0.22.1 to v0.22.5 have no remote listener. The gateway API binds
  `127.0.0.1` on a random port, reached with a control-socket ticket (the desktop app's path). The Webapp listener
  (`gateway/webapp_listener.py`, `webapp.enabled`, `webapp.host`, `webapp.port` in `config.yaml`) exists from
  v0.22.6.
- `runtime.describe` `capabilities`:
  - v0.22.1 to v0.22.5: `durable-admission-v1`, `event-replay-v1`, `local-cli-create-v1`, `acp-editor-policy-v1`,
    `acp-session-mcp-v1`
  - v0.22.6 to v0.23.0: those, and `clarify-batch-v1`
  - v0.23.1: those, and `plugin-rpc-v1`, `session-client-v1`, `session-transcript-v1`, `session-list-picker-v1`
  - v0.23.2 to v0.23.3: those, and `session-list-cursor-v1`
  - v0.23.4: those, and `client-identity-v1`, `client-activity-v1`
- `groups.attachment.upload` is in the legacy dispatch only from v0.22.6. The authority serves it on every tag it
  exists on.

### Webapp cookie binding, Bearer auth, and plugin routing (v0.22.7 to v1.1.0)

- **Gateway-suffixed cookies and sign-in binding:** When `app.state.ui_surface == "webapp"` and `auth_required == True`,
  `hermes_cli/webapp_sign_in.py` appends `_<16hex>` (a digest of `HERMES_HOME`) to every auth cookie
  (`hermes_session_at_<gw>`, `hermes_session_rt_<gw>`, `hermes_session_provider_<gw>`) and requires an HMAC-bound
  `hermes_webapp_signin_<gw>` cookie on cookie-authenticated requests. Password sign-in sets all four; native RFC 8252
  sign-in never receives `hermes_webapp_signin_<gw>`, so lending bare cookies into a WebView fails with `302 /auth/login`
  (single-provider auto-SSO) or `302 /login` on HTML routes and `401` (`no_cookie` or `signed_out`) on `/api/*`.
- **Bearer auth works everywhere:** `Authorization: Bearer <native_token>` short-circuits before the cookie and CSRF
  gates (`hermes_cli/dashboard_auth/middleware.py`) across v0.22.0 to v1.1.0 on both Webapp and standalone dashboard:
  HTML plugin routes, `/api/plugins/*` REST routes, `POST /api/webapp/socket-ticket` (Webapp plugin WS), and
  `POST /api/auth/ws-ticket` (standalone dashboard WS).
- **HashRouter and `defaultEnabled: false`:** Standalone `hermes dashboard` uses `BrowserRouter` (`/kanban`), while
  Webapp (`apps/desktop/dist-webapp`) uses `HashRouter` (`#/kanban`), ships bundled Kanban with `defaultEnabled: false`
  gated by local browser `localStorage` (`hermes.desktop.pluginDecisions.v2`), and does not load standalone
  `/dashboard-plugins/*` bundles.
- **Kyllene behavior:**
  - `PersistentCookiesStorage.webCookies` excludes both bare and `_<gw>` `hermes_session_rt` cookies while still lending
    `hermes_session_at_<gw>`, `hermes_session_provider_<gw>`, and `hermes_webapp_signin_<gw>` for password sessions.
  - Plugin URLs append `#<relativePath>` (e.g. `/hermes/kanban#/kanban`) when no hash is present so `HashRouter` routes
    to the plugin while `BrowserRouter` ignores the hash.
  - **Desktop (JCEF):** Native-token sessions send `Authorization: Bearer` via a volatile header map on `sameGateway`
    non-`/auth/*` requests without lending native cookies, strip `Authorization` on `/auth/*` or off-gateway redirects,
    refresh proactively before expiry, and recover on `/login`, `/auth/login`, or `/api/*` 401.
  - **Android:** Standalone `hermes dashboard` (`session_authority == false`) keeps in-app WebView cookie lending
    (including HTTPS `__Host-` / `__Secure-` cookies) and password sessions stay in-app on both surfaces. Native-token
    opens on Webapp (`session_authority == true`) hand off directly to the browser (`LocalUriHandler`) instead of
    bouncing in WebView, and WebView login-bounce recovery handles both `/login` and `/auth/login` with an Open link
    fallback on repeat failure.

## 2. Gateway API server (later / "lite" mode)

All routes (`gateway/platforms/api_server.py:1749`, `api_server_runs.py:236`); `/p/<profile>/...` prefix
for multi-profile. Docs omit several of these (marked *).

- Health/discovery: `GET /health`, `/health/detailed`, `/v1/health`*, `/v1/models`, `/api/model/options`*, `/v1/capabilities`, `/v1/skills`, `/v1/toolsets`
- OpenAI compat: `POST /v1/chat/completions`, `POST /v1/responses`, `GET|DELETE /v1/responses/{id}`
- Runs: `POST /v1/runs` → `GET /v1/runs/{id}` · `GET /v1/runs/{id}/events` (SSE) · `POST .../approval` · `POST .../steer`* · `POST .../stop`
- Sessions: `GET /api/sessions`* (`limit≤200, offset, source, include_children, title, include_hidden`) · `POST /api/sessions`* · `GET|PATCH|DELETE /api/sessions/{id}`* · `GET .../messages` (`limit≤500, offset, order, include_compacted`) · `POST .../fork` · `POST .../chat` · `POST .../chat/stream` · `POST .../model`*
- Artifacts*: `POST /v1/artifacts/upload` (raw body, `Content-Type` allowlisted, `X-Artifact-Filename`; 201 receipt) · `GET /v1/artifacts/download/{id}` (one-shot)
- Jobs: `GET|POST /api/jobs`, `GET|PATCH|DELETE /api/jobs/{id}`, `POST .../pause|resume|run`
- Rooms*: `/v1/room-members/{invitations,capabilities,grants/refresh,grants/revoke}`

Runs API details:
- `POST /v1/runs {input, session_id?, model?, instructions?, previous_response_id?, conversation_history?}`; headers `Idempotency-Key` (1–255 visible ASCII), `X-Hermes-Session-Key`.
- SSE: frames carry `id: <seq>`; resume with `Last-Event-ID` or `?last_seq=`; `replay.truncated` if backlog was dropped; comment frames `: open`, `: keepalive`, `: stream closed`.
- Events: `run.queued|started|completed|failed|cancelled|interrupted|stopping|steered`, `message.delta {delta}`, `message.interim {text, already_streamed}`, `reasoning.available {text}`, `tool.started {tool, preview}`, `tool.completed {tool, duration, error, preview≤500}`, `approval.request`, `approval.responded`, `subagent.start|complete` (goal, child_session_id, tokens, cost_usd, ...). Envelope: `{event, run_id, timestamp, seq, ...}`.
- `run.completed` carries `output, usage{input,output,total,cache_read,cache_write}_tokens, runtime{provider,model}`; failed carries `error`, `turn_exit_reason`; any terminal may carry `pending_steer`.
- Approval: `POST /v1/runs/{id}/approval {choice: once|session|always|deny (aliases approve/allow), request_id?, all?}`; 409 `approval_not_pending|approval_not_active`.
- Steer: `{input|message|text}`; 409 `run_not_accepting_steer`.
- Session stream (`/api/sessions/{id}/chat/stream`) uses different names: `run.started`, `message.started`, `assistant.delta`, `assistant.commentary`, `tool.started|completed|failed`, `tool.progress`, `assistant.completed`, `run.<status>`.
- 429 when `max_concurrent_runs` (default 10) is exceeded.

---

## 3. Push notifications

No FCM/APNs in Hermes. There is an **ntfy platform adapter** (`plugins/platforms/ntfy/adapter.py`;
`NTFY_TOPIC`, `NTFY_SERVER_URL`, `NTFY_TOKEN`) — a candidate for "approval waiting / run finished" pings
without Google services. Otherwise: foreground service holding the WS.

## 4. Prior art
- Official Desktop (Electron/React): `apps/desktop/` — the reference for the remote-gateway flow.
- Android: hermes android client v1.0.8 (Wi-Fi/Tailscale) — https://p.codekk.com/detail/6a720a32564c0c1097d45dfa
- iOS: `andyst-dev/hermes-ios` (uses a dashboard mobile bridge `/api/mobile/chat` — **not present upstream**).
