# Updating a tool result in chat

A gateway plugin can show a read-only result below its tool after the
assistant finishes. Kyllene on Android and desktop uses the gallery and
file actions of a normal reply. Refreshing never submits a prompt or
changes transcript rows.

## Try it

On a disposable Hermes Agent v0.23.4 gateway, copy
[the sample directory](examples/result-studio) to
`$HERMES_HOME/plugins/result-studio`. Enable `result-studio` under
`plugins.enabled`, use in-process plugins and enable the `swatches` toolset.
Restart the test gateway and connect Kyllene to its session-authority
listener. In a new chat ask the agent to call `paint_swatches` once.
After the blue swatch, a gold one joins the gallery about twelve seconds
later. Reopen the chat to see the latest pair. The sample holds up to 32
jobs in memory until the gateway restarts.

## Version 1

1. Return a JSON object from a registered tool with ordinary fallback text
   and `"kyllene_result_v1": "job_id"`. Use a fresh opaque ID of 1–64 ASCII
   letters, digits, underscores or hyphens. Keep the result under 8 KiB.
   Use the session supplied by Hermes, never one from model arguments.
2. Register `chat_result.v1` with `ctx.register_rpc`. Key the read-only lookup
   by the authorized session and job ID. Return null for missing or mismatched
   jobs. Save the latest complete snapshot before returning the handle and
   before announcing each change.
3. Call `ctx.emit_to_session(session_id, "chat_result.v1", {"id": job_id,
   "revision": 2})` after each change. Keep the snapshot available for a
   later read even when no listener is present. A hosted plugin needs a
   task that retains its plugin context. The example uses an in-process timer.

Kyllene checks for `plugin-rpc-v1` in `runtime.describe` and resolves the
tool's enabled owner from `plugins.manage` with action `list`. The plugin
key and name must match. Only that owner's registered method supplies
content. Events signal a refresh. Older peers keep ordinary tool output.

A complete snapshot looks like this.

```json
{"id":"job_id","revision":2,"text":"Ready","files":[{"name":"note.txt","base64":"SGk="}],"final":true}
```

Use increasing positive integer revisions. Set `final` on the last snapshot,
including a terminal error with a plain-text explanation. Keep useful files
in that snapshot. Avoid repeating them in the assistant reply. Dismissing
a result hides it locally and leaves the job running. Reopening reads the
current snapshot independently of event replay.

Text is literal (up to 8,192 characters). Supply up to 16 files in order,
with at most 4 MiB of standard Base64 in total. Names start with an ASCII
letter or digit and contain only ASCII letters, digits, dots, hyphens and
underscores, up to 120 characters. Send bytes directly. Paths, URLs and
executable previews are unsupported. Kyllene groups images by native file
type and offers other files, including video and audio, as downloads.
Invalid entries are skipped.
