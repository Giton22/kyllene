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
   For a direct chat use the tool context's Hermes-supplied `conversation_id`
   for storage and notifications. It survives physical session rotation on
   compression. Use `session_id` only as a fallback on older hosts. Never
   take either ID from model arguments. This example is for direct chats,
   since delegated tools can inherit a parent's conversation ID.
2. Register `chat_result.v1` with `ctx.register_rpc`. Key the read-only lookup
   by the RPC handler's authorized `session_id` and job ID. Return null for
   missing or mismatched jobs. Save the latest complete snapshot
   before returning the handle and before announcing each change.
3. Call `ctx.emit_to_session(conversation_id, "chat_result.v1", {"id": job_id,
   "revision": 2})` after each change. Keep the snapshot available for a
   later read even when no listener is present. A hosted plugin needs a
   task that retains its plugin context. The example uses an in-process timer.

Kyllene checks for `plugin-rpc-v1` in `runtime.describe` and resolves the
tool's enabled owner from `plugins.manage` with action `list`. The plugin
key and name must match. Only that owner's registered method supplies
content. When reopening a physical row, Kyllene accepts a different
conversation only if the authenticated resume for that row returns the
same canonical `session_id` and `stored_session_id`. Events signal a refresh.
Older peers keep ordinary tool output.

A complete snapshot looks like this.

```json
{"id":"job_id","revision":2,"text":"Ready","files":[{"name":"note.txt","base64":"SGk="}],"final":true}
```

Use increasing positive integer revisions. Set `final` on the last snapshot,
including a terminal error with a plain-text explanation. Keep useful files
in that snapshot. A newer matching snapshot with `"final":true` and no
usable content clears progress and leaves only the ordinary tool output.
Empty nonfinal updates are ignored. Avoid repeating files in the reply.
Results can appear even when tool activity is hidden and the assistant
has no reply text. Dismissing a result hides it in the current view and
leaves the job running. It can reappear after you navigate away and back.
Reopening reads the current snapshot independently of event replay.

Text is literal (up to 8,192 characters). Supply up to 16 files in order,
with at most 4 MiB of standard Base64 in total. Names start with an ASCII
letter or digit and contain only ASCII letters, digits, dots, hyphens and
underscores, up to 120 characters. Send bytes directly. Paths, URLs and
executable previews are unsupported. Kyllene groups images by native file
type and offers other files, including video and audio, as downloads.
Invalid entries are skipped.

### Optional labeled values

For short lists, add a `view` to the snapshot. Keep a readable summary in
`text` and in the ordinary tool output. For example, a transit tool and a
reading digest can use the same shape.

```json
{"id":"route_1","revision":1,"text":"North 7 min, West 12 min","view":{"v":1,"kind":"facts","rows":[{"label":"North","value":"7 min"},{"label":"West","value":"12 min"}]},"final":true}
{"id":"digest_1","revision":2,"text":"Two new items in seven days","view":{"v":1,"kind":"facts","rows":[{"label":"New items","value":"2"},{"label":"Window","value":"7 days"}]},"final":true}
```

Use exactly these view and row keys. Include 1–8 rows in display order.
Each label and value is a nonblank literal string of at most 48 and 128
UTF-16 code units respectively. A missing or blank summary, unsupported
version, extra key or invalid row discards the whole view. The usual text
and file rules still apply. Include the view again on every revision that
needs it, including the snapshot returned after a chat reopens.

The client checks for `plugin-rpc-v1` before reading. This capability covers
the lookup only. Older readers can ignore the view. A snapshot never asks
for input or sends an answer.

## Optional feedback on a completed result

A plugin can offer one choice, a short answer and a Send button. This is
feedback to the enabled tool owner. Never treat it as execution approval,
a credential prompt or authorization for another operation.

For interactive jobs, record the plugin's stable registered name alongside
the job ID in the original completed tool result. Preserve both in history.

```json
{"text":"Route options available","kyllene_result_v1":"route_1","kyllene_owner_v1":"routes"}
```

Kyllene pairs a stored call only with a unique matching result in the
immediately following group of tool rows. Call IDs may repeat in later
rounds. The recorded name must match the single enabled owner independently
resolved from the tool registry. A mismatch prevents lookup. An older
result without the name supports display only. Neither the name nor a
snapshot can select a recipient. Keep registered names stable and never
reuse a job ID for a different offer in the same session and plugin.

Register both `chat_result.v1` and `chat_action.v1` with `ctx.register_rpc`
in the same plugin. The action is an opt-in plugin method. A gateway with
`plugin-rpc-v1` provides transport only. Keep the read handler free of side
effects. To offer feedback add this member to a final snapshot with text.

```json
{"chat_action_v1":{"id":"stop_1","expires":1893456000,"choice":"Choose stop","options":["North","West"],"field":"Time"}}
```

A reading digest can use the same UI with a different action.

```json
{"chat_action_v1":{"id":"reading_1","expires":1893456000,"choice":"Choose topic","options":["Art","Music"],"field":"Author"}}
```

Use a fresh action ID with the same syntax as job IDs and an integer
Unix expiry in seconds. Include exactly the five keys shown. Supply 2–5
distinct options. Labels and options are nonblank literal strings up to 48
UTF-16 code units without controls, formatting characters or line separators.
Use short localized labels. Keep instructions readable in the summary on
clients that ignore this member. An unnamed profile, missing owner, invalid
form or expired offer leaves no usable submit control.

Only an explicit Send can call `plugin.<owner>.chat_action.v1`. Kyllene
shows the recipient separately, checks the original connection and chat,
resolves ownership again and rereads the offer before sending. For example:

```json
{"session_id":"chat_a","profile":"work","id":"route_1","revision":1,"action":"stop_1","choice":"North","value":"12:00"}
```

In the handler, require the host-authorized nonblank session and the
serving profile. Look up the job in that scope. Under one transaction,
require the current revision, unconsumed action ID, unexpired offer, exact
choice and a nonblank answer of at most 120 UTF-16 code units without
ISO controls (U+0000–001F and U+007F–009F). Validate before consuming
the offer. Reject mismatches, including duplicate submissions from
other viewers. Never route by a name in the form. Record the feedback,
consume the offer and replace the snapshot with a higher revision without
the consumed action before acknowledging. Preserve consumption across
restarts or retire unavailable jobs. A successful receipt echoes the
original job, revision and action.

```json
{"id":"route_1","revision":1,"action":"stop_1","accepted":true}
```

A missing or mismatched receipt leaves delivery unconfirmed. Check the
producer before trying again. The client never retries automatically or
sends feedback as chat. Reopening reads the current snapshot and can offer
a still-open form. Drafts are local to the visible form.
