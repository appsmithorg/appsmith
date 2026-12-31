# Appsmith MCP server

An embedded [Model Context Protocol](https://modelcontextprotocol.io) server that lets an MCP client (e.g. an LLM
agent) build and edit Appsmith applications through a safe, structured API. It runs on `127.0.0.1:8092`, is fronted by
Caddy at `/mcp`, and authenticates callers with per-user bearer tokens (`mcp_…`) issued from **Profile → MCP tokens**.

Agents never author raw widget DSL, SQL, JS, or `{{ }}` bindings — they call tools and the server compiles them under
the caller's own permissions (the closed-vocabulary invariant). Every tool call stays bounded by the caller's ACL, and
mutating/destructive operations go through a prepare/confirm handshake.

## Release notes

### Reading and changing the canvas size (APP-17014)

Two tools for the canvas size of an application. The size is one of `FLUID`, `DESKTOP`, `TABLET_LARGE`, `TABLET`
or `MOBILE`.

- **`read_canvas_size`** `{ applicationId }` returns `{ size, revision }` and nothing else from the application.
  A stored value that is missing or not in the list reads as `FLUID`.
- **`update_canvas_size`** `{ applicationId, revision, size, branch? }` changes the size. It returns
  `{ size, previousSize, revision, changeId, deployNote, gitWarning? }`.
  - It needs governance (Mongo and Redis). Without governance the tool is not registered.
  - `revision` comes from `read_canvas_size`. A stale revision gives `revision_conflict`. Read again, then retry.
  - A size outside the list is refused by the input schema before the tool runs.
  - A git-connected application needs `branch`, as every other write does. Its answer has `gitWarning`, and
    `deployNote` leaves out the publish step.
- **Only for applications that use the fixed layout.** Any other application gets the code `not_fixed_layout`
  from both tools.
- **Showing the change:**
  - The change is saved to the edit copy. Publish the application to show it in the deployed app.
  - An editor that is already open shows the new size after a reload.
  - A git-connected application also needs a commit.
- **Other codes:**
  - `canvas_size_unavailable`, from both tools. The application could not be read. Check the `applicationId` and
    that you can open the application, then retry.
  - `canvas_size_update_failed`. The change could not be confirmed. It may or may not be saved. Read again
    first. Retry only when the size did not change.
- **Older servers:** `update_canvas_size` calls `PUT /api/v1/applications/{id}/app-layout`. A server without
  that route gives the code `canvas_size_update_unsupported`. Ask the Appsmith administrator to upgrade the
  server. `read_canvas_size` works on older servers.
- A change is listed by `list_changes`. It has no rollback record. To undo it, call `update_canvas_size` with the
  previous size.

### Building and checking an app with no browser (APP-16911)

Gaps found while an agent built a data app through MCP alone. The vocabulary stays closed: an agent still writes
no raw JavaScript and no `{{ }}` binding.

- **New apps** use evaluation version 2, as apps made in the editor do.
- **REST requests** (`create_rest_api`, `update_action`):
  - a `Content-Type` header from a fixed list, and a multipart body
    (`{ type: "multipart", fields: [{ key, type, value }] }`, with `type` text, file, array or json);
  - computed values: `{ expr }` (the JS object expression grammar), `{ store }` and `{ param }`. `{ param }`
    reads what a JS object function passes with `{ run, with }`;
  - a value can be written short: plain text, a number or a boolean is `{ literal }`;
  - `runBehavior` and `timeoutMs`;
  - `get_action` returns `request`, the request in the form the tools take.
- **JS objects** (`create_js_object`, `update_js_object`):
  - steps `repeat` (a bounded loop, at most 1000 passes) and `wait` (at most 10 seconds). A `repeat` cannot sit
    in another `repeat` or in a `forEach`, and its steps cannot `call` another function;
  - `{ errorStatus: true }` inside `onError` gives the HTTP status of the failed query;
  - functions `concatArrays`, `flatten`, `contains`, `isEmail`, `parseCsv`, `replaceTokens`;
  - constants can be nested JSON;
  - `read_js_object` takes `collectionId` or `name`, and `include` (`signatures`, `definition`, `source`);
  - `update_js_object` takes `functionEdits: { set, remove }` to change single functions.
- **Pages**: `create_page` returns `layoutId` and `pageRevision`. A page edit returns the revision of the page as
  the server stored it. A `revision_conflict` lists `changedSince`, the caller's own MCP changes since the
  revision that was sent.
- **Checking**: `get_page_errors` checks one page with no browser (see its description for what it finds and
  what it cannot). `create_js_object`, `update_js_object` and `update_action` add `pageErrors` to their answer.
- **Approvals**: a prepared confirmation lives 15 minutes (`APPSMITH_MCP_CONFIRMATION_TTL_MS`), and
  `list_pending_approvals` lists the ones that still wait.
- **Validation errors** name the closest valid option ("did you mean"). A value that fits none of several allowed
  shapes gets the reason for each shape. An expression or a step is matched to one shape by its key, so its error
  is about that shape only.

### Authoring gaps closed from the Banner-editor exercise (APP-16052)

Findings from building an internal admin app through MCP, all fixed without widening the closed vocabulary
(agents still never author raw JS, Mongo commands, or `{{ }}` bindings):

- `create_js_object` now sends `applicationId` (the server answered 400 `INVALID_PARAMETER` without it, so every
  create failed) and one JSAction per function, as the web editor does, so functions are listed and runnable.
- `update_js_object` now writes the compiled body through `PUT /collections/actions/{id}/body` (the PATCH route
  nulls `body`, so updates never changed code before) and diffs functions into `actions.added/updated/deleted`
  (`functions` replaces the whole set; absent functions are deleted). The server allowlist gains exactly that body
  route. `read_js_object` reports `authoredBy` (`mcp` or `editor`) and returns the compiled `source` only for
  MCP-authored objects; editor-authored JavaScript is never returned to the agent and is never overwritten by
  `update_js_object` (rename only), because the closed grammar cannot re-express it and hand-written code is where
  hardcoded secrets live. A code-only change moves the object's revision.
- `create_mongo_query` filters take `op` from a closed enum (`eq` default, `ne`, `gt`, `gte`, `lt`, `lte`, `in`,
  `nin`, `exists`) — the soft-delete predicate `{ deleted: { $ne: true } }` is now expressible. Values may be
  `{ date: '<ISO 8601>' }` (normalised to a full UTC date-time, which Extended JSON requires) or a DatePicker's
  `selectedDate` tagged `as: 'date'`; both compile into a compiler-owned `$date` wrapper so the plugin stores a
  BSON date (compile-verified; a live smoke test is tracked on the issue).
- `patch_widgets` accepts `inputType: MULTI_LINE_TEXT` and the literal `labelText`, `defaultCheckedState`,
  `defaultSwitchState`, `defaultOptionValue` props that `read_semantic_page` already reported, type-checked per widget
  family.
- Widget-property audit: `patch_widgets` now covers every literal property-pane setting of the 18 supported widget
  types (about 110 keys), and `read_semantic_page` reads the same keys back. Each is a closed literal copied from the
  widget's own pane — enums (label position, font sizes and families, alignment, button variant, compact mode, time
  precision, file types …), bounded numbers, colors under the shared color grammar, ISO dates, or binding-free text —
  and every family-specific key is checked against the widget's real type, so a mismatch is refused instead of
  written as a dead property. Theme presets are accepted by name (`borderRadius: 'M'`, `boxShadow: 'L'`) and stored
  as the pane's CSS value; a literal on a style prop replaces its theme binding. A table's default row is now
  settable: `defaultSelectedRowIndex` while multi-row selection is off (`-1` = none), `defaultSelectedRowIndices`
  while it is on, with `multiRowSelection` switchable in the same update, and `defaultFrom` binds it to another
  widget or a query field. Correction from the earlier round: checkbox, switch and radio keep their caption in
  `label` (`labelText` belongs to select/multiselect); `labelText` on those widgets was a dead property and is now
  refused with the right key named. The ownership table covers all 46 buildable widget types and is pinned by a
  test that re-derives it from the client widgets' property-pane sources.
- Security review of the audit: `image` / `defaultImage` (patch and build) are validated as absolute http(s) URLs,
  normalised and refused if they carry quotes, backslashes, parentheses or whitespace, because the image widget
  interpolates the value raw into a CSS `url("…")` rule; `tooltip` / `labelTooltip` refuse markup (the button renders
  its tooltip as HTML); the CSV `delimiter` is one of `,` `;` `|` tab.
- Follow-ups from the reviews above, all landed: every cross-object JS `call` site carries a runtime call-depth guard
  (a per-object `mcpCallDepth` counter, limit 32) so a cycle closed through editor-authored or drifted code is
  stopped at run time too, not only the statically detectable ones. The original one-line layout guards sibling
  calls as well; the readable layout writes a sibling call as a plain `await this.<name>(…)`, because create and
  update refuse every sibling cycle before writing (`callCycleProblem`); `update_js_object` refuses a rename onto a
  name another JS object or query on the page already uses (`name_taken`); stored definitions are decoded once per
  body (bounded cache) so the cycle check stays cheap on large pages; one `patch_widgets` update's props are capped
  at 64 KB; `inspect_page` reports `narrow-canvas` for nested content laid out by an earlier MCP version at the
  parent's column span, with an executable full-width relayout as its suggested fix; `read_semantic_page` reports
  every inner canvas as the 64-column grid it is, lists a Tabs widget's hidden tabs in `tabsHidden`, and reads a
  numeric-string tab order back as a number; and the MCP build workflow now also runs on widget-pane and widget-factory
  changes, giving those PRs the fast standalone MCP check (the workspace-wide client unit-test job, which feeds the
  merge gate, already runs the ownership drift test on every client PR).
- Keyboard tab order and tab ordering. `patch_widgets` accepts the platform-level `tabOrder` (Accessibility > Tab
  order: a positive integer on every focusable widget, `null` back to automatic top-to-bottom, left-to-right order)
  and `read_semantic_page` reports it; the build path leaves it automatic, which already follows the compiler's
  reading-order layout. On a Tabs widget, `reorderTabs` takes the existing tab labels in the wanted order (a
  permutation, checked exactly) and rewrites each tab's index; `defaultTab` must name one of the widget's tabs;
  `read_semantic_page` reports a Tabs widget's `tabs` in display order.
- Nested canvases are laid out on the full 64-column grid. The compiler budgeted a container's, modal's, tab's or
  list card's content at the parent widget's own column span and wrote that span as the inner canvas width, while the
  client snaps every canvas to 64 columns whatever its pixel width, so a modal's fields rendered in the left half of
  the modal and shrank again at each nesting level; the patch and lint paths read the same wrong width and refused
  full-width fields ("the canvas is only 32 columns wide"). Build, edit, move, resize and lint now use 64 columns
  inside every canvas. Apps built by earlier MCP versions keep their narrow layout until their nested widgets are
  resized (a `patch_widgets` resize to the full width fixes them).
- JS-object `call` cycles are refused (`call_cycle`): at create and update, the definition's call graph is joined
  with the embedded definitions of the other compiler-authored objects on the page and any cycle, sibling or
  cross-object, is rejected instead of compiling into awaited calls that would recurse until the evaluation worker
  dies (Hacktron finding on PR #42311). The check runs under the object's post-update name, and a rename is refused
  (`rename_breaks_calls`) while another compiler-authored object on the page still calls the old name, because the
  server does not rewrite compiled calls. Residual risk, accepted for now: editor-authored and drifted objects are
  opaque to the compiler, so a cycle through hand-written code is not detectable statically; a runtime depth guard
  in the compiled function prologue is the tracked follow-up.
- `wire_event` gains `{ call: { object, function, args? } }` → `Object.function(...)`, identifier-only (arguments are
  scalar literals or widget-property refs) and checked against the application's JS objects before writing.
- JS-object functions gain a closed expression/statement grammar (`builder/jsExpr.ts`): `params`, ordered `steps` (`let`/`set`
  locals, `run` a query with `with` parameters and an `into` result, `if`/`else`, `forEach`, `throw`, `return`,
  `showAlert`, `storeValue`, `resetWidget`) and expression trees (literals, `param`/`var`/`widget`/`query`/
  `constant`/`store` refs, arithmetic and comparison operators, and string/array/number/date/boolean functions such as
  `split` with a named separator, `trim`, `map`/`filter` with `{ item }`, `unique`, `number`, `date`, `isoString`).
  The Banner editor's `splitLines`, `splitDomains`, related-field validation and Save orchestration all compile from
  structure; the agent never writes JavaScript, regular expressions or member access, and node count, depth,
  statement count and parameter count are capped. With a governance store, the compiled body is readable code: one
  statement per line, indented, with no marker. Its definition is saved first in the `mcp_js_definitions` Mongo
  collection, keyed by the caller's organization and the SHA-256 of the exact body. Each JS-object listing loads
  the records for its bodies, so `read_js_object` returns a `definition` to edit and send back. An object is
  compiler-authored only while its body still has that exact hash. Records do not expire. Without a definition
  store, or when the caller's organization is unknown, the body is written in the original layout: one line with
  the definition embedded as a base64 block comment, recognised when the decoded definition recompiles to the code
  byte for byte. EE workflow logic always uses that layout. An object whose code is edited in the editor after the
  compiler wrote it (a rename, a hand edit) reads back as `authoredBy: 'editor'`, with `definitionState: 'drifted'`
  for the original layout and `'none'` for the readable one. Agents recreate such an object from a definition
  rather than update it. When the store cannot be read, objects read as `authoredBy: 'editor'` with
  `definitionState: 'unavailable'` until it can. Security posture of the grammar: no agent expression is ever the receiver of a method call (array
  functions run on a coerced real array, string functions on a primitive), widget/query names may not be host
  globals or platform functions, property paths are dot-separated identifiers with prototype segments refused,
  locals may not shadow any identifier the compiler emits, and the definition marker is parsed in linear time.
  Version-1 markers remain readable. A legacy single-field `returns: { user: "email" }` (also `name` or
  `username`) is returned as an explicit `{ object: { user: "email" } }` literal record, so editing it preserves
  its meaning. New definitions use version 2 to distinguish the current-user leaf. Rolling back the MCP server
  leaves these objects executable, but the older server cannot read their version-2 definitions for editing.
- A `js-objects` guide (`get_guide` slug `js-objects`, resource `appsmith://guide/js-objects`) documents the
  definition grammar. Its operator, function and separator tables are rendered from the compiler's own exports and
  its worked examples are compiled in the test suite, so it cannot drift from what the compiler accepts. It also
  maps the everyday Appsmith JavaScript idioms the Ask AI assistant teaches (`Query.run({ id })`, `storeValue`,
  `showAlert`, `new Date`, optional chaining, `.map`) onto definition shapes, and names what is not available inside
  a function (`try`/`catch`, `navigateTo`, timers, regular expressions) with the workaround for each.
- `create_mongo_query` values accept `{ param: '<name>' }` (bound as `this.params.<name>`) so a function's computed
  values reach a write through `run … with`; `patch_widgets` accepts `defaultFrom` (a widget-property or query-field
  ref) on input/select/multiselect/radio/checkbox/switch/datepicker defaults.
- Corpus-driven extension (an analysis of 21,121 JS objects / 7,043 distinct functions from the internal cluster put
  "calls another function" ahead of every other missing construct combined): `{ call: "name", args? }` awaits a
  sibling function of the object (`this.name(...)`) and `{ call: { object, function }, args? }` awaits a function of
  another JS object of the application, as a value or as a statement with `into`. The callee is never an expression:
  a sibling must be a function of the same definition, a cross-object pair must exist in the application (checked
  before writing, exactly as `wire_event { call }` does), and neither is allowed inside the synchronous per-item
  callbacks; a function may not call itself directly. The check is page-scoped (entity names are unique per page). Measured
  on the same corpus, expressible distinct functions rise from 20% to 34%. A `showAlert` message may now be an expression,
  rendered through `String(...)`.
- Grammar extensions from the milestone-2 review: a `{ table, column }` leaf reads a selected-row column whose name
  is not an identifier (`tblOrders.selectedRow["instance ids"]`, JSON-encoded); `run` takes an `onError` failure
  branch (a compiler-owned try/catch whose error is never exposed); `showModal`, `closeModal` and `navigate` are
  statements. The `create_js_object` / `update_js_object` handlers refuse a definition nested deeper than 64 JSON
  levels before the recursive schemas run.
- Two MongoDB hardening changes found while tracing `this.params` and object-typed bindings end to end:
  - A run-time binding in a filter's equality position is emitted as `{ "$eq": {{ … }} }`, never bare. The browser
    chooses each execute parameter's data type and the server trusts it, so a viewer who crafts the request can send
    `{ "$ne": null }` typed as an object for ANY binding (an Input's text included); MongoDB compares the operand of
    `$eq` as a literal, so the clause can no longer become an operator. Still open, server-side: `$in` lists and
    range operators (an Extended-JSON regex or `$minKey` element) need a strict-values flag in the Mongo plugin.
  - A missing `this.params.<name>` reaches Mongo as a bare `null`, which on a non-`_id` field matches every document
    lacking the field and in a `$set` writes null. So after creating a query that reads params, the handler pins
    it to `MANUAL` through `PUT /api/v1/actions/runBehaviour/{id}` (the only route that sets `userSetOnLoad`; the
    server otherwise auto-switches a widget-bound query to run on page load, and drops the field from a create
    request); if the pin fails the query is removed again (fail closed) and the agent is told, and only if that removal
    also fails is the query reported as still present with the manual remediation. That route joins the server
    allowlist. A function's
    `run … with` passes its values through a compiler-owned guard that throws `missing query parameter: <name>` on
    `undefined` instead of sending it.
- Every builder now uses the one `RAW_EXPRESSION` gate exported from `schema.ts` (the `pages` and `theme` copies
  lacked the U+2028/9 line separators), and the page-name schema is shared by `wire_event` and the grammar.
  The always-false `isReadOnlyAction` predicate is gone; its reasoning lives in the comment above
  `isAutoRunnableAction`.
- `inspect_page` container-clipping and the auto-grow cascade measure content from children rows; the Appsmith
  client stores an inner canvas's `bottomRow` in pixels, which produced ×10 false "45 vs 450" warnings and ×10
  resize suggestions.
- Collection mutations surface the Appsmith error code on failure (`… (400) [AE-…]`) instead of a bare status.

Not changed, by design: `run_action` still refuses to auto-run any DB query, including a Mongo FIND — that gate is a
prior security decision, not a mis-classification.

### Authenticated MCP surface — off by default

The MCP server is **disabled by default**, on new deployments and on upgrades alike. An existing instance never gets
an agent-facing endpoint by taking an image upgrade: an administrator turns MCP Server on. Once enabled, the
authenticated surface is still reachable only with a valid, user-scoped `mcp_…` token that the user creates for
themselves.

When MCP Server is on, its **data layer** (datasource discovery + structured SQL/REST query creation + action reads)
and **restricted JS objects** are on too. So turning on MCP Server gives every user who creates a token the
datasource, query and JS-object tools, under that user's own permissions. An operator turns either layer off by
setting its environment variable to `false`. Only the value `false` turns a layer off: `0`, `off`, `no` and an empty
value leave it on.

**How to enable.** Turn on MCP Server in Admin Settings → MCP Server. The `APPSMITH_MCP_ENABLED` gate is enforced
server-side: the auth filter is evaluated per request, so while it is off `mcp_…` tokens are rejected (401) and
cannot be created or rotated at all — not merely deprived of the `/mcp` route. (Applying the change restarts the
backend process, which re-reads the configuration.)

| Variable                    | Default | Effect when disabled                                                                                                                                         |
| --------------------------- | ------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `APPSMITH_MCP_ENABLED`      | **off** | Opt-in. While off, `/mcp` returns a 404 `mcp_disabled` JSON, `mcp_…` bearer tokens are rejected server-side (401), and users cannot create or rotate tokens. |
| `APPSMITH_MCP_DATA_ENABLED` | **on**  | Set to `false` to turn off. While off, datasource/query tools are unregistered; spec authoring + reads remain.                                               |
| `APPSMITH_MCP_JS_ENABLED`   | **on**  | Set to `false` to turn off. While off, restricted JS-object tools are unregistered.                                                                          |

Governed and destructive tools additionally require a MongoDB + Redis backend (`APPSMITH_DB_URL` /
`APPSMITH_MONGODB_URI` and `APPSMITH_REDIS_URL`); without them the server starts with read + spec-authoring tools only.

### Session limits

Sessions are bounded per instance and per user, with an idle TTL. When a user starts a session beyond their cap, the
server evicts that user's own least-recently-active session instead of rejecting the new one — so clients that
reconnect without cleanly closing (dropped SSE streams, proxy timeouts) are never locked out by their own stale
sessions. The instance-wide cap stays a hard limit (HTTP 503), since evicting across users would let one user
displace another's sessions. All three limits are tunable; invalid or unset values fall back to the defaults, and
values above the sanity ceilings (10000 sessions, 24 h TTL) are clamped — both with a startup warning.

| Variable                             | Default         | Effect                                                               |
| ------------------------------------ | --------------- | -------------------------------------------------------------------- |
| `APPSMITH_MCP_MAX_SESSIONS`          | 100             | Instance-wide cap on concurrent MCP sessions (hard 503 when full).   |
| `APPSMITH_MCP_MAX_SESSIONS_PER_USER` | 25              | Per-user cap; at the cap the user's oldest session is evicted.       |
| `APPSMITH_MCP_SESSION_TTL_MS`        | 900000 (15 min) | Idle session lifetime; every request on a session refreshes its TTL. |

### Running more than one replica

Session records live in the Redis that `APPSMITH_REDIS_URL` names — the same Redis every Appsmith deployment already
requires for the server's own web sessions — so any replica can serve any session, and the human's answers to
approval prompts are relayed back to the pod that asked. That is what makes MCP work behind a load balancer with two
or more Appsmith pods (each running its own MCP process): MCP clients send no cookies, so without a shared store
every request that landed on the _other_ pod answered 404, and ordinary sticky sessions cannot help. There is no
setting: Redis is a hard dependency of Appsmith itself, so the MCP process requires `APPSMITH_REDIS_URL` and refuses
to start without it. (An in-memory session store exists only as the unit-test default of `createMcpHttpServer`.)

How it works, and what it costs:

- The **record** is shared; the live transport is not. A pod that receives a request for a session it has never
  seen rebuilds a server for it and replays the client's own `initialize` (so elicitation detection matches the
  original pod), then serves the request. The record's idle TTL and the session caps above are enforced from Redis,
  so an eviction or a client `DELETE` on one pod takes effect everywhere.
- **Approval prompts** ride the tool call's own response stream (never the standalone GET stream, which may be
  open on another pod). The client's answer may land on any pod; that pod forwards it over Redis pub/sub to the pod
  holding the prompt. Each pod subscribes its own channel at startup and refuses to serve (503) if it cannot.
- Prompt budgets (per confirmation and per session) and the git-state read cache are still counted per pod, so
  with N replicas they are bounded by N× the documented limits.
- The raw bearer is never stored; the record carries its SHA-256 and every request is re-authenticated upstream.
- Idle while `APPSMITH_MCP_INTERNAL_SECRET` is empty. The MCP process runs in every container, even while MCP
  Server is off in Admin Settings. The backend creates the secret when MCP is turned on and clears it when MCP is
  turned off. While the secret is empty (or only whitespace), MCP:

  - opens no Redis or MongoDB connection, and skips the startup checks below;
  - answers `/health` with 200 and `"status": "idle"`, so an unused MCP does not mark the container unhealthy;
  - answers `/mcp` with 503;
  - logs one line at startup that says it is idle.

  MCP leaves idle when the `mcp` program restarts with a secret. Save & Restart in Admin Settings does that. So does
  the backend's startup repair when MCP is on but the secret is empty: it writes the secret and restarts `mcp`. If
  MCP Server is on and MCP still logs that it is idle, the backend log says why the secret is missing.

  On a multi-org EE instance, turning MCP on writes the secret but restarts nothing. So, while idle, MCP reads
  `/appsmith-stacks/configuration/docker.env` every 5 seconds. When the secret appears there, MCP logs it and stops.
  supervisord (`autorestart=true`) restarts it with the secret. It waits until it has run 10 seconds, longer than
  `startsecs`, so supervisord counts the run as a successful start. MCP does not watch when `docker.env` already has
  a secret at idle start: something loaded later empties it, and a restart would not help. Limits:

  - On a multi-pod install, the backend on the other pods keeps its empty copy of the secret until that container
    restarts. Restart the containers once after first turning MCP on.
  - A secret set only outside `docker.env` is never seen. Restart the container after setting it.
  - If the secret is written in the second between `run-with-env.sh` loading `docker.env` and MCP's first read,
    MCP logs that the secret is overridden and stays idle. Restart the container.
  - On a shared network volume, file attribute caching can delay the wake-up by up to about a minute.

  A secret set outside `docker.env`, such as a container environment variable or `pre-define.json`, takes
  precedence. MCP then never idles, even while MCP Server is off. The backend still refuses MCP calls while it is
  off.

- Fail-loud: MCP never falls back to per-pod memory. At startup, once the secret is set:

  - A missing `APPSMITH_REDIS_URL`, or one that is not `redis://`, `rediss://` or `redis-cluster://`, stops the
    MCP process within a second. supervisord stops retrying after `startretries` (FATAL).
  - Any other failure to connect retries inside the process. This covers a host that does not resolve or answer,
    a refused connection, a wrong password, and a Redis ACL that forbids `SUBSCRIBE`. It also covers MongoDB when
    governance is configured.
  - One attempt runs these stages in order, each with its own limit:

    | Stage                                                                                            | Limit |
    | ------------------------------------------------------------------------------------------------ | ----- |
    | Governance store, when configured: MongoDB (35 s) and Redis (30 s) in parallel, then index setup | 60 s  |
    | Session Redis                                                                                    | 30 s  |
    | Session relay subscriber                                                                         | 30 s  |
    | Cleanup after a failed attempt                                                                   | 5 s   |

    An attempt stops at the first stage that fails, so one attempt takes at most about 2 minutes. After cleanup,
    MCP waits 5 s before the next attempt. The wait doubles each time, up to 60 s.

  - Each failed attempt logs one line that names the connection, its env var and the cause. For example:
    `Appsmith MCP could not connect: session Redis (APPSMITH_REDIS_URL): ... Retrying in 5 s (attempt 1).`
  - While it retries, MCP does not listen, and the container healthcheck reports MCP down. MCP starts listening
    as soon as every connection succeeds, without a restart. This covers a cause fixed outside MCP, such as DNS,
    the network, or a Redis ACL. MCP reads its env only once, so a fix to `APPSMITH_REDIS_URL` or the MongoDB URL,
    such as a corrected password, needs a container restart.
  - A wrong password is retried too. The 60 s cap is the wait between MCP attempts, not between logins. Within
    one attempt, node-redis tries to log in again every few seconds, so a wrong Redis password fails many logins
    per minute. A wrong MongoDB password fails once per attempt. If MongoDB or Redis, or a proxy in front of
    them, locks an account after failed logins (for example LDAP-backed MongoDB authentication), fix the URL
    promptly or stop MCP until it is fixed.

  A relay subscription that fails before serving starts keeps MCP from listening, and startup retries it. A later
  socket blip is logged, node-redis reconnects on its own, and `/health` keeps returning 200.

- An external Redis with a restricted ACL user needs read/write on `appsmith:mcp:*` keys, `EVAL` (`@scripting`;
  governance releases locks and consumes one-time confirmations through two short Lua scripts), and
  `PUBLISH`/`SUBSCRIBE` on the `appsmith:mcp:relay:*` channels.
- Upgrading: an existing instance switches to the shared store on its first start with this build, with no action
  required. Sessions then survive an MCP process restart.

Operating it:

- `APPSMITH_REDIS_URL` must resolve to **one Redis shared by every replica** (the Helm chart's bundled Redis, or an
  external one), which is already the case wherever the Appsmith server itself works across replicas. A per-pod
  Redis on `127.0.0.1` would share nothing.
- Each MCP process opens two extra Redis connections (a client and a pub/sub subscriber) on top of governance's.
- During a rolling upgrade, pods still on the old build keep private sessions, so a session opened on one kind of
  pod answers 404 on the other until the rollout completes; clients re-initialize per the MCP spec.
- Redis keys, all TTL-bound: `appsmith:mcp:session:*` (records, the idle session TTL),
  `appsmith:mcp:sessions:*` (cap indexes, 24 h after their last write), `appsmith:mcp:pending:*` (prompt routing,
  the idle session TTL floored at the 10-minute prompt-timeout ceiling); channel `appsmith:mcp:relay:<pod>`. A Redis
  flush drops every session (clients re-initialize); a rollback leaves nothing behind once the TTLs pass.
- Batched JSON-RPC responses are not relayed (the SDK clients never batch); a batched prompt answer that lands on
  the wrong pod times out.

### Tool annotations for hosted clients

Every tool carries MCP tool annotations (`readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`) so
hosted clients can decide what needs a human's approval without asking on every call. The classification lives in
one table, `src/toolAnnotations.ts`; the server refuses to register a tool that is missing from it, and a unit test
pins the table against the live tool list, so a new tool cannot ship un-annotated.

- **Reads and lists** (`list_*`, `get_*`, `read_*`, `inspect_page`, `validate_app_spec`, `resolve_workspace`) are
  read-only and idempotent. `run_action` is read-only too (the server only executes provably read-only actions) but
  is marked open-world because it reaches the datasource.
- **Authoring writes** (`build_application`, `edit_page`, `patch_widgets`, `create_*`, `update_*`, ...) are
  non-destructive: revision-checked and recorded as changes (layout edits also keep a rollback snapshot). `create_*`
  tools that look the entity up by name first (datasources and queries) are also marked idempotent.
- **`prepare_*`** mints a one-time confirmation and changes nothing else, so it is a non-destructive write; the
  matching **`confirm_*`** is the destructive half. `confirm_commit` and `create_branch` are also open-world (they
  push to the customer's git remote), as is `confirm_run_action`.

Why it matters: the ChatGPT app (and the Codex runtime it uses for MCP) treats a tool with **no** annotations as
destructive and open-world, which means an approval per call. Under its non-interactive policy that approval is
denied, and the model reports the whole server as having no usable tools. With the annotations, reads and
non-destructive writes run without a prompt; only the `confirm_*` tools ask. claude.ai and Claude Code ignore the
hints and keep their own approval flow. Governance on the server is unchanged: the annotations describe the
handshake, they do not replace it.

### Auto-publish on creation, and application URLs

`build_application` **automatically publishes (deploys) the app it just created** and returns an `editorUrl` and
`viewerUrl` for the default page, so the agent can hand the user a working link immediately.

- **New apps only.** Auto-publish applies solely to the app created by that same call — a brand-new app has no
  existing deployed state to clobber. **Re-publishing** an existing app (including that app after later edits) keeps
  the governed `prepare_publish` → `confirm_publish` flow (Mongo + Redis backend required), which also refuses to
  publish git-connected apps. When governance is configured, the auto-publish itself is recorded as a change record;
  on ungoverned deployments it emits a structured `appsmith_mcp_auto_publish` log event, so a deploy is never silent.
- **Publishing does not make the app public.** `isPublic` is a separate ACL switch; publishing only materializes the
  viewer copy for users who already have access to the app. Admins should note that newly created (possibly
  half-built) apps therefore become visible in view mode to workspace members with access — the agent is instructed
  to finish wiring and re-publish before sharing the viewer link, since the auto-published copy is just a scaffold.
- **Publish failures never fail the create.** The app is still created; the result carries a
  `warnings: ["created but not deployed: …"]` entry with a coarse failure class (never the raw error).

The absolute origin for the returned URLs resolves in this order, failing closed to root-relative paths
(`/app/<appSlug>/<pageSlug>-<pageId>/edit`):

1. `APPSMITH_MCP_PUBLIC_ORIGIN`, when set to a valid bare http(s) origin (scheme + host + optional port; no path,
   query, fragment, or credentials — an invalid value is dropped with a startup warning).
2. Otherwise, per session from the initialize request's `X-Forwarded-Proto` (must be exactly `http`/`https`) and
   `Host` headers (charset-checked, and required to be in `APPSMITH_MCP_ALLOWED_HOSTS` when that allowlist is set).
3. Otherwise root-relative URLs — never a guessed absolute origin. If the import response lacks slugs, the URLs are
   omitted and the ids are still returned.

| Variable                     | Default | Effect                                                                                   |
| ---------------------------- | ------- | ---------------------------------------------------------------------------------------- |
| `APPSMITH_MCP_PUBLIC_ORIGIN` | unset   | Preferred absolute origin for `editorUrl`/`viewerUrl` (e.g. `https://apps.example.com`). |

### Git awareness (M7): status reads, a branch gate, agent branches, and governed commits

**BREAKING for agents editing git-connected apps.** Every mutating tool that targets an application (layout edits,
events, theme/page changes, query/action/JS-object mutations) now takes a `branch` parameter. For a git-connected
app it is **required** and must equal the target app's current branch; a missing or mismatched value fails with
`git_branch_required` / `git_branch_changed` carrying the current branch, so recovery is a single retry. The gate
read **fails closed**: when the app's git state cannot be read, the mutation is rejected (`git_state_unknown`)
instead of proceeding. Previously, edits on git apps proceeded with only an advisory warning. Non-git apps are
unaffected — the parameter is optional and ignored.

- **`read_git_status` (always on).** A whitelist projection of the app's git state: connection, current/default
  branch, clean/dirty with modified-entity counts, protected branches, and the remote **host only** — never
  `gitAuth`, keys, or the full remote URL. `compareRemote: true` (default **false**) opts into a remote fetch for
  `aheadCount`/`behindCount`.
- **`create_branch` (governed).** Creates an agent branch under the **reserved `mcp/` namespace** (byte-exact
  prefix; remainder `[A-Za-z0-9_-]{1,60}`; at most 5 `mcp/` branches per application). **Creating a branch PUSHES
  the new ref to the customer's git remote under the instance deploy key** — remote CI/webhooks configured to run
  on branch pushes will run on `mcp/*` refs; operators should account for that egress. Appsmith is
  branch-per-application and has no checkout, so the result returns the **new branched `applicationId`**; all
  subsequent edits for that branch must target it. Creating a branch exports the application, creates the ref, and
  pushes, so the call gets the same 120s outbound budget as a commit; past that budget the tool returns
  `create_branch_timeout`, which tells the agent the server is most likely still finishing and to retry the **same**
  name. When the name already exists, the `branch_exists` error carries that branch's `applicationId` and editor URL
  (resolved server-side through `checkout-ref`, a local operation that never pushes), so an agent whose earlier call
  timed out continues on the branch it already made instead of creating another; at the 5-branch cap,
  `mcp_branch_limit` lists the existing `mcp/` names, and `create_branch` with one of them returns its id the same
  way. The lookup is best-effort: a branch with no application on this instance (for example one that exists only on
  the remote) or one held by a concurrent git operation comes back id-less, and the error says so. MCP clients that
  enforce their own tool-call timeout below 120s still abort on the largest applications; the retry-same-name path
  recovers the id. A human branch named `mcp/*` falls inside the reserved agent namespace — keep human branches out
  of it. Agents never delete branches; humans remove stale `mcp/` branches via Appsmith's branch UI.
- **`prepare_commit` / `confirm_commit` (governed): commit implies push.** Appsmith's commit API **always pushes to
  the customer's git remote after the local commit** — there is no commit-without-push and no separate push
  endpoint. Because of that, MCP commits are allowed **only on `mcp/` agent branches**: both tools refuse unless a
  fresh, fail-closed read shows the target app's branch is byte-exact `mcp/`-prefixed (`confirm_commit` re-reads at
  confirm time; any other branch fails with `git_commit_branch_forbidden`). The commit message is one printable
  line (max 200 characters; control and Unicode bidi/format characters rejected; must not start with `[`) and the
  server prepends a non-strippable `[mcp] ` marker, so agent-authored commits are always identifiable in git
  history. Author/committer identity always derives from the session user server-side — the MCP never sends author
  fields — and amend is pinned off. A missing git author profile fails with an error telling the user to set it in
  Appsmith.

  **Human approval and elicitation (all destructive operations).** `prepare_commit` returns a one-time confirmation
  (15-minute TTL by default, bound to the app, branch, message, and current content revision — drift between prepare and
  confirm fails) plus relay text the agent must show the user. On MCP clients that declare **elicitation** support,
  `confirm_commit` prompts the human directly ("Commit ALL current changes on branch mcp/… and PUSH to the
  remote?"); only an explicit accept proceeds, and decline/cancel/timeout leave the confirmation unconsumed
  (bounded at 3 prompts per confirmation, after which it is invalidated). The same elicitation layer guards
  **every** destructive confirm tool — `confirm_delete_page`, `confirm_delete_action`, `confirm_delete_js_object`,
  `confirm_publish`, `confirm_rollback`, `confirm_run_action`, `confirm_remove_widgets`, and `confirm_commit`: each
  prompt states the
  operation's load-bearing facts (what is deleted/deployed/run, with any agent-controlled text quoted and
  sanitized), a declined or unanswered prompt never consumes the one-time confirmation (the same token remains
  usable after the user approves), and each `prepare_*` tool returns relay text for the fallback posture.
  Prompting is also bounded **per session**: at most 20 approval prompts in total (across all confirmations) —
  beyond that budget, elicitation-capable confirms refuse with `elicitation_budget_exhausted` instead of prompting
  (closing the re-prepare prompt-fatigue loop; a new session resets the budget).
  **Honest fallback:** without an elicitation-capable client the confirmation
  prompt depends on the agent relaying it — the one-time token and relay text are the fallback posture (the
  **relay posture**), and no server rule (mcp/-only, TTL, one-time token, content binding) relaxes either way.
  Client support for elicitation varies (e.g. VS Code and some desktop MCP clients support it; many others do not
  yet) — operators should assume the fallback posture unless they know their client. Note for operators: an
  approved commit pushes to your remote under the instance deploy key, so remote CI/webhooks watching branch
  pushes will run on `mcp/*` commits.

  **Non-accept reasons (tool-result contract).** When a prompt does not end in approval, the confirm tool's
  result carries a `reason` field naming what actually happened, alongside the stable `code` and
  `attemptsRemaining`: `declined` (the user said no — an accept whose optional boolean came back `false` also
  counts as declined), `cancelled` (the user dismissed the prompt), `timeout` (no answer within the wait
  window), `accepted_without_confirm` (the client accepted but returned a malformed confirm value — never
  approval), and `client_error` (the client failed to deliver or answer the prompt — the human never saw it; a
  sanitized, untrusted-marked `detail` string carries the client's error text). An explicit accept counts as
  approval even when the client's UI returns no boolean at all — bare accept/decline button UIs are common.

  **Broken-client degradation.** A `client_error` outcome does not charge the per-confirmation or per-session
  prompt budgets (the human never took part), and it switches the rest of the session to the relay posture: the
  refusal instructs the agent to show the user the `prepare_*` relay text, obtain explicit approval, and call
  the confirm tool again, which then proceeds without another prompt — a client that declares elicitation but
  cannot render it no longer dead-ends every destructive operation. Each prompt outcome is also logged to
  stderr with the client name/version from the MCP initialize handshake
  (`Appsmith MCP elicitation tool=… outcome=… client=…`), so broken client fleets are identifiable from server
  logs.

  **Operator knobs.**

  | Env var                               | Default | Effect                                                                                                                                                                       |
  | ------------------------------------- | ------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
  | `APPSMITH_MCP_DISABLE_ELICITATION`    | off     | Forces the relay posture for every session; no elicitation prompts are sent.                                                                                                 |
  | `APPSMITH_MCP_STRICT_ELICITATION`     | off     | Requires in-band prompts: non-elicitation clients are refused (`elicitation_required`) and a `client_error` never degrades to the relay posture. Wins over the disable knob. |
  | `APPSMITH_MCP_ELICITATION_TIMEOUT_MS` | 120000  | How long a confirm waits for the human's answer before a `timeout` outcome (clamped at 10 minutes).                                                                          |
  | `APPSMITH_MCP_CONFIRMATION_TTL_MS`    | 900000  | How long a prepared confirmation (publish, commit, rollback, delete, run) stays valid. Kept between 1 minute and 60 minutes.                                                 |

  An approval prompt that times out does not use up the confirmation. The agent can call the confirm tool again,
  also from a new session, until the confirmation expires or has been prompted 3 times. After that, prepare a new
  one. `list_pending_approvals` returns the caller's own confirmations that still wait. Each entry names the
  operation, the confirm tool, the entity and the revision. It does not hold the other arguments of the confirm
  tool, such as the page to delete or the widget names: pass the ones sent to the prepare tool, or prepare again.

  The confirm tool checks the revision on every call. It prompts the user when the session supports elicitation.
  In a session that does not, the agent must show the user the approval request and get their answer first.

  Clients that do not reset their tool-call timeout on MCP progress notifications may abort the confirm call
  before the default 120s elicitation wait ends (the server sends keep-alive progress pings only when the caller
  supplied a `progressToken`). If your client times out mid-prompt, lower
  `APPSMITH_MCP_ELICITATION_TIMEOUT_MS` below the client's tool-call timeout or set
  `APPSMITH_MCP_DISABLE_ELICITATION` and rely on the relay posture.

  Publishing from MCP remains disabled for git apps: the deliverable is the `mcp/` branch and its branch-scoped
  review URL — the user reviews on the branch, merges via Appsmith's branch UI or a pull request on the remote,
  then deletes the `mcp/` branch.

## Adding an edition (EE) MCP tool

Edition tools (EE: workflows) plug into a seam so the hourly CE→EE sync never conflicts. CE ships every
`src/ee/extensions/*.ts` as an `export *` of the matching `src/ce/extensions/*.ts`; an edition replaces only those
files. Checklist:

1. **Replace only these files**: `src/ee/extensions/{catalog,api,tools,capabilities,routeContract}.ts`, and on the
   server `filters/McpAllowlistExtensions.java`. Never edit `src/ce/extensions/*` or any core file (`app.ts`,
   `builder/*`, `toolAnnotations.ts`, `McpAllowlistWebFilter.java`, ...); the contract comments in
   `src/ce/extensions/*.ts` are the spec.
2. **Catalog and annotate every tool** in `catalog.ts`: an `EXTENSION_TOOL_CATALOG` entry (name, gate, summary) and an
   `EXTENSION_TOOL_ANNOTATIONS` entry. `catalog.ts` is data only, with `import type` and nothing else, because core
   modules read it at load. Optional: `EXTENSION_GUIDES` (served by `get_guide` and `appsmith://guide/<slug>`) and
   `EXTENSION_SERVER_INSTRUCTIONS` (appended to the initialize instructions).
3. **Register in `tools.ts`** through `host.registerTool`, or `host.registerGovernedOperation` for a destructive
   operation (item 5), never `server.tool`. `registerTool` throws for a name that is not catalogued, and for a
   caller-supplied annotations object. Both skip a tool whose gate is off, so register every tool unconditionally.
   Any runtime import from `app.ts` there may only be used inside functions (`app.ts` imports `tools.ts`).
4. **Gates**: use a core gate (`always`, `data`, `governance`, ...) or an edition gate `extension:<name>`. Every
   `extension:<name>` needs an `EXTENSION_GATE_REQUIREMENTS[<name>]` (`requires` / `provides`, shown in
   `get_capabilities`' `disabledCapabilities` while off) and is decided per session by `resolveExtensionGates(api)`
   in `tools.ts`. The resolver runs live at every session build (initialize, and rehydration on another replica)
   and is never stored. Missing, non-`true`, a throw, or no answer within `EXTENSION_GATES_TIMEOUT_MS` (5 s) all
   mean off. Because it is re-resolved per build, an entitlement change mid-session can make replicas disagree about
   one session until the client reconnects — the same posture as `isAdmin`. `host.gates` is frozen.
5. **Destructive operations are governed pairs.** `host.registerTool` refuses `destructiveHint: true`, and a
   non-read-only tool that leaves `destructiveHint` unset. Register a destructive operation with
   `host.registerGovernedOperation` instead. It adds a prepare tool and a confirm tool, and the host runs the
   one-time token, the git branch gate and the user's approval prompt. The edition supplies a spec schema, `plan`
   and `execute` (see `GovernedOperation` in `src/ce/extensions/tools.ts`). Requirements:

   - Catalog both tools with `governed: true`. They are on only when their gate is on and governance is configured,
     and `get_capabilities` reports the same.
   - Annotate the prepare tool as a non-destructive write and the confirm tool `destructiveHint: true` (not
     read-only).
   - In `execute`, write through `ctx.governance.execute` with `expectedRevision: target.revision`.
   - Set `target.applicationId` to the application the operation changes, so confirm runs the git branch gate.
     Set it to `null` only for a target that belongs to no application, such as an EE workflow. Confirm then skips
     the gate and ignores `branch`.

   **Labelling rule for reviewers:** any tool that triggers, runs or publishes a workflow, or has any other external
   side effect, must be annotated `destructiveHint: true`, so it must be a governed pair. Annotations are not access
   control: server-side licence and ACL enforcement on `/api/v1/workflows` stays mandatory.

6. **Capabilities**: `capabilities.ts` returns extra top-level `get_capabilities` sections; a key that collides with
   a core section is refused. An edition's override must keep a `workflows` section with an `available` key
   (`extensions.test.ts` asserts it).
7. **API and routes**: add methods in `api.ts` through the `request` it is handed (never `fetch`), describe them in
   `routeContract.ts`, and allow each endpoint in `McpAllowlistExtensions.java`:

   - `extensionPathPrefixes` declares the edition's own route families (EE must declare `/api/v1/workflows`).
   - `extensionRules` must be written as literal `McpAllowRule.rule(HttpMethod.X, "...")` calls — the route-contract
     test parses that form and counts every `rule(` / `new McpAllowRule(` / `HttpMethod.`, so a constant,
     concatenated, `HEAD` or helper-built rule fails it. Paths use literals and `{var}` segments only.
   - `extensionReservedSegments` applies only under the edition's prefixes; list every literal sibling route there so
     a `{var}` rule cannot match it (EE workflows: `token`, `trigger`, `publish`, `import`, `export`,
     `createResolutionPage`, as applicable).

   The route-contract test checks that every wrapper route is allowed and that every extension rule is called by
   some wrapper.

**Where each check fails.** Catalog, annotation and guide-slug collisions, and an edition gate with no
`EXTENSION_GATE_REQUIREMENTS` entry, throw at **module load** (the server will not start, and every test that
imports the module fails). A bad registration (uncatalogued, destructive, or with caller-supplied annotations, or a
governed pair that is not catalogued `governed: true` or is annotated wrongly) throws inside `buildMcpServer`, so **every initialize fails** while the process stays up — keep a server-building
test like those in `extensions.test.ts`. An API method that shadows a core one throws in **every
`createAppsmithApi` call**. A capability section that overwrites a core one throws on **every `get_capabilities`
call**. On the server, an extension rule outside `extensionPathPrefixes()`, a prefix in a core route family or with a
segment outside `[a-z0-9-]`, a catch-all or regex variable, or anything touching `mcp-tokens` makes
`McpAllowlistWebFilter` throw at construction, so **the server will not start**;
`McpAllowlistWebFilterTest.defaultFilter_validatesAndAppendsTheEditionExtensions` catches it in CI.
`src/extensions.test.ts` is edition-neutral, so keep it green after overriding.

## Local development

Copy `.env.example` to `.env` and run the package standalone. See that file for the full set of variables. A
reachable Redis is required (`APPSMITH_REDIS_URL`; the example points at the local Appsmith server's Redis on
`127.0.0.1:6379`), because sessions always live there; the process refuses to start without it.
