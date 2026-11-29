[README](../../README.md) · [Wiki Home](README.md)

# Web Console, Sessions, Usage & Budgets

The console is splice's browser view of your sessions, accounts, providers, spend and settings, served on this machine
by the daemon's control plane. Its design is called Night Deck. This page covers opening it, what every page shows and
does, how plan usage and prices are read, daily budgets, and the splice manager that lives in the composer.

## Open the console

```bash
splice console               # sign a browser in and open the console
splice console --no-browser  # print the sign-in page's file address for a browser you open yourself
splice login                 # the same, for signing in: the console opens on Accounts
```

The console answers on the control port, `control_port` under `[daemon]`, 3096 by default, on loopback only, so the
address is `http://127.0.0.1:3096`. A browser that opens the port's root lands on Accounts; any other client that asks
the root gets the word `splice`.

```toml
[daemon]
control_port = 3096
```

`splice console` starts the daemon if it is not running, asks it for a single-use code, and sends the browser to a
page in the state folder that carries only that code. The console trades the code once for its own key and removes it
from the address, so no address a history or a log keeps opens anything. The code expires after two minutes and works
once, for one browser. `--no-browser` writes the same page and prints its file address instead of opening a browser,
for a session's browser tool or a machine with no display. With an action word, the same command drives an already open
console page (`snapshot`, `read`, `tap`, `fill`, `press` and others); see
[cli-reference.md](cli-reference.md#status-diagnostics-and-console-controls).

If a browser holds no key splice accepts (a new browser, a cleared browser store, a rotated management key), every
page shows a **Locked** card reading **Waiting for sign-in**, with the command to run in a terminal (`splice console`)
and a **Copy** button. Run it. The tab it opens signs the browser in, every other open tab of that browser hears it,
and the lock lifts and the page reads again where it stood, with no reload.

### Night and Day

The switch at the top right of every page, labelled **Appearance** with **Night** and **Day**, changes the look. The
choice is kept in this browser (`splice-console-theme`) and holds across pages and reloads. The console starts in
Night and does not follow the operating system's setting.

### Keys and the control plane

| Key | Where it lives | What it opens |
| --- | --- | --- |
| Management key | `~/.splice/state/mgmt-key` (installs made before v0.4.0 keep theirs at `~/.claude-codex/state/mgmt-key`, which splice keeps reading in place) | The control plane's data and control API; answers only on this machine |
| Turn key | Derived from the management key, shared across the install | Every head's turn, status-line and resume-hook routes, but not management routes |
| Console key | Derived from the management key under its own scope; held by the signed-in browser (`splice-console-access-key`) | The routes the console reads and changes; never a peer's own rows |
| none | | `/health` reports the version without a key; the console's pages and fonts carry no data and need none |

`splice rotate-key` replaces the management key while the daemon runs, and the old key, the turn key and the console
key made from it are refused at once, so every open console locks until `splice console` signs it in again. The old
keys stay known as splice's by their SHA-256. A session splice launches reads its turn key through Claude Code's key
helper, so after a rotation its next request reads the new key and goes on, on the same head, with nothing you typed
lost. A command started inside an older session drops the old turn key it inherits, and a head that forwards your own
Anthropic login refuses it rather than sending it on.

Two kinds of session are stranded by a rotation: a session launched before the helper, which holds its turn key in its
environment, and a session on a Claude head that holds logins of its own whose own login is not one of them (its launch
proof carries the turn key it was launched with, and the head answers that its splice key is not valid). A rotation
also replaces the MCP access key, and a running session reaches the MCP servers splice hosts with the key it was
launched with.

```bash
splice rotate-key
splice sessions relaunch   # repeat until it reports none left
```

`splice sessions relaunch` relaunches each such session on its own head, resumed. It leaves a session that is working,
waiting on an answer or holding words you have not sent, and the session it runs in, where they are and names each.

To follow a session's reply as it is written, the control API streams it with the same key:
[docs/live-reply.md](../live-reply.md) describes the route (`GET /api/sessions/<id>/live`, loopback control plane only).

## The pages

The top bar lists seven pages. Each is one HTML file served by the control plane, and every page reads its data from
keyed `/api/*` routes:

| Page | Address | What it is for |
| --- | --- | --- |
| Sessions | `sessions.html` | Every running session on a board of teams; open one to read it, answer it, steer it, and see its suggested tasks and chapters |
| Accounts | `accounts.html` | Each login as a lane on a time axis: serving now, when a limit lifts, which needs sign-in; add, order, rename, sign out. The first page |
| Teams | `teams.html` | Teams of sessions as bands: the lead, its members, their week, the messages between them |
| Providers | `providers.html` | Every command splice runs, its models, prices, sign-in and logs; Add provider (`?open=add`) and Compare models (`?open=compare`); one command's panel opens with `?cmd=<command>` |
| Activity | `activity.html` | Requests and spend for the last 5 hours, 7 days or 30 days, where they went, and the latest requests, each opening its full record |
| Server | `server.html` | Team server mode: keys, people, budgets, upstreams, usage and the admin audit log |
| Settings | `settings.html` | The settings splice holds, one part at a time, each saved the moment it changes |

Old addresses redirect with their query kept, so bookmarks keep working:

| Old page | Now |
| --- | --- |
| `requests.html` | `activity.html` |
| `usage.html` | `activity.html` |
| `models.html` | `providers.html` |
| `compare.html` | `providers.html?open=compare` |

Pages rest when nothing changes (a page whose data did not change draws nothing), type is one size on every screen and
scales with browser zoom, and a wide window shows more of Teams, Providers, Activity and Settings instead of drawing
the same page larger.

### What every page shares

- **Top bar.** The seven page names; the current one is marked. **Server** is always in the bar; on a daemon without
  server mode it opens a card saying so.
- **Need float.** A button beside the bar that appears when something waits on you and says how many: **N need you** on
  Sessions (sessions waiting on an answer), Accounts (logins at a limit or signed out) and Teams (members waiting), and
  **Restart · N** on Providers and Settings (saved changes that take effect when their command or splice restarts).
  Pressing it dims everything else on Sessions and Accounts, opens the first waiting member on Teams, and opens the
  command (Providers) or the Splice part (Settings) that holds the pending change.
- **Status lamp.** Each page shows **Live** (or **Not answering** when splice does not reply) and the time. A page that
  loses the daemon keeps what it drew.
- **Lamps.** One vocabulary everywhere: serving now, next up, ready, at a limit, needs sign-in, working, needs you,
  stalled, idle, ended.
- **Saving.** A setting saves the moment you pick it, and its row says what splice answered: **Saving**, **Applied** (in
  effect now), **Saved**, **At restart** (written, takes effect when splice restarts) or **Not saved** with the reason
  (the old value comes back).
- **Keyboard.** `Escape` closes the open panel, menu or session. `/` searches on Sessions, Activity and Settings.
  `Ctrl+K` or `Cmd+K` focuses the composer where there is one.
- **Composer.** Only Sessions and Accounts have one; see [Sessions](#sessions) and
  [The composer's controls](#the-composers-controls).

### Sessions

The board shows every running session, one column per team. With nothing open the header says **Nothing needs you** or
**N sessions need you**, with a line of counts (working, stalled, idle, teams, groups) and **Live** with the time.

**The board.**

- A column is a team you made, a group the board found, or **Not in a team**. A group is the sessions that share a git
  worktree (**Worktree · project**) or a project (**Project**), two or more of them; a group is a view, not a team
  splice keeps, until you name it or drop a session on it, which makes it a team.
- A column's header carries one lamp in its worst state, the counts (**N need you**, **N stalled**, **N working**, **N
  idle**), a spark of requests over the hour, a strip of states, and a line of what it is doing. Quiet columns fold to
  their headers; **Collapse** and **Folded · N sessions · show** fold and unfold one, and the choice is kept in this
  browser.
- A column's **...** menu: **Message the team**, **Rename** (or double-click the name), **Stop all**, **Move all to a
  model** and **Disband team** (its sessions stay live). **New team** at the end starts an empty one; drop a session on
  it to start a team around that session.
- A row is one session: its lamp, name, state (**Working**, **Needs you**, **Idle**, **Silent**, **In line**, or a stall
  such as **Silent** and **Retrying**), turn count, and a provider dot. A session waiting on you shows **Needs input**
  and its question right on the row, answerable there. The chevron expands a row into the last thing it said, chips
  (model, provider, login, project and worktree, turns, the running request's phase) and three buttons: **Open chat**,
  **Message** (puts `@name` in the composer) and **Stop**. **Expand all** and **Collapse all** do every row.
- A stalled row carries its one fix: **Switch to <login>** when its login is signed out, or **Continue on <model>** when
  its plan is at a limit or its provider keeps failing.
- Drag a row to another column to move the session between teams, or a column header to reorder teams; with a row
  focused, `Alt+Left` and `Alt+Right` move it one column. `Enter` or `Space` opens it.
- The search box (**Search names, projects, what they are on**, also `/`) dims rows that do not match and lists ended
  sessions from history that do, under **Ended · matching <text>**.

**The right rail with nothing open** shows the fleet: **Model calls a minute**, **Working now**, **Fleet state** (share of
the last hour), **Providers** (sessions by provider), **Account headroom** (the week each login that reports one has
left, and when it resets), **Since you last looked** (finished, started, asked you, got stuck since you last left the board) and
**Ended · N**, ended sessions by project; press one to list them. An ended session opens read-only from its kept
conversation.

**An open session.** Press a row, or open `sessions.html#<session id>`. The header names the team and project, the
session, its model, its login and its state. Teammates appear as pills above the conversation; press one to switch.

- The conversation is drawn by the session reader (below) from the transcript splice reads, and the reply as it is
  written. **Earlier messages · Show** loads older pages. A line **New since you last looked · N** marks what you have
  not seen, and **New messages below** appears when you have scrolled up while more arrives.
- A working line under it says what the session is doing (**Working**, **Thinking**, **Streaming**, **Compacting**,
  **Waiting in line**, **Waiting on you**) with the seconds.
- When the session waits on you, its question sits above the composer as a numbered list, headed **Permission · <tool>**
  or **Question**. Press the option or its number (`1` to `9`); an option such as "Something else" opens a line to type
  what to do instead. The answer is pressed in the session's own terminal as the key you would have pressed.
- The steering row: **Message** (focuses the composer), **Redirect** (stops the turn, then sends the words you type in
  **Stop and tell it...**), **Continue on...** (the same session on another provider and model),
  **Switch account...** (another login of its command) and **Stop** (ends the current request and keeps the session).
- If conversations are not being read, the page says **Reading conversations is off. Turn it on in Settings**
  (Settings, Storage, **Show conversations in Sessions**). Other notes: **No transcript**, **Transcript did not load**.

The open session's right rail holds its facts and actions: the state and the **Model**, **Provider** and **Account**
rows; **Suggested tasks** and **Chapters** when it has any; **In this state** (each minute of the last hour); **Live
request** (**Sent**, **Streaming**, **In line** or **Compacting**, its age and retries); **Activity** (requests in
five-minute blocks); **Context** (its last request against its window); **Turns**, **Started**, **Team**, **Worktree**,
**Folder**; **Actions** (**Stop**, **Continue on...**, **Switch account...**, **Move to team...**, **Copy SendMessage
line**, **End this session**, which keeps its conversation); and **Name** (**Rename**, which is kept in this browser
only, with the `SendMessage(to="<name>")` line another session uses to message it).

Writing to a session, answering it and stopping its prompt work only for a session splice opened in a terminal it
drives; for any other session splice refuses in words and says to do it in the terminal the session runs in. A running
request can still be stopped from the head's side (`POST /api/heads/<command>/turns/<turn>/stop`), which **Stop** uses
when it finds one.

There is no Resume button: a session that ended opens read-only from its kept conversation, and resuming one is done in a
terminal with Claude Code's own resume.

**The composer on Sessions.** With a session open, a message goes to it (the line under the box reads **To <session> ·
<model> · <login>**). Type `@` to address a team (`@team-name` reaches every member) or another session. With nothing
open and no `@`, the message goes to the splice manager (**To the manager · N live sessions**). Type `/` for **/stop**,
**/end**, **/continue**, **/switch**, **/rename**, **/team** and **/help**; each acts on the open session. `Enter` sends
and `Shift+Enter` makes a new line. A message goes in as text through `POST /api/sessions/<id>/say`.

The routes behind Sessions: `GET /api/sessions`, `/api/heads`, `/api/heads/<command>/turns/live`, `/api/teams`,
`/api/perf/turns`, `/api/accounts`, `/api/sessions/history`, `/api/sessions/<id>/screen`, `/transcript` and `/live`; and
for the acts `POST /api/sessions/<id>/say`, `/answer`, `/stop`, `/end`, `/continue`, `/relaunch`, `POST
/api/heads/<command>/turns/<turn>/stop`, `POST /api/auth/<command>/switch`, and the team routes under
`/api/teams`.

### Accounts

The first page. The centre is a time axis: each login is a lane sitting where it becomes usable again, from **now** on
the left through the coming days to a **needs sign-in** zone on the right. The heading reads **When each account is
usable again**, and **Add account** is at the top right. With no account yet it shows **Set up your first account**
with sign-in cards for each provider that signs in with a login, a card for **API keys & local models** (which opens
Providers), and the commands `claude`, `splice setup` and `splice desktop on`.

- **Provider bar.** With more than one provider, pills (**All** and each provider with its count) choose which
  providers share the timeline. The choice is kept in this browser.
- **A lane** shows the login's name, its state (**serving now**, **next up**, **ready**, **back <day time>**, **at a
  limit**, **needs sign-in**), its **Week** and per-model meters, and a reset badge (**N resets**) when a Claude plan
  has limit resets to spend. A signed-out lane has a **Sign in** button. A command with two or more logins can be
  reordered: drag the grip (**Drag to reorder**) or press `Alt+Up` and `Alt+Down`; the order is the one splice moves
  through them and is saved with `PUT /api/auth/<command>/order`. **Use now** on a ready or next lane pins that login
  (`POST /api/auth/<command>/switch`; the pin is kept in `account-pins.json` and survives restarts).
- **The lane's menu (...)**: **Sign in** or **Use now**, **Inspect**, **Rename**, **Move to the top**, **Copy login**
  and **Sign out**. Rename saves a name for the login (`PUT /api/accounts/names/<ref>`, or `PATCH
  /api/auth/<command>/accounts/<label>`); Sign out removes the login (`DELETE /api/auth/<command>/accounts/<label>`)
  on one press.
- **Inspect** (press a lane): the login, each limit window with its reset time, **Limit resets** (**Use one**, then a
  confirmation that says what it clears and that it cannot be undone, **Reset now** or **Cancel**; `GET` and `POST
  /api/auth/<command>/resets` and `/reset`), **Sessions on it**, **Moved onto it today**, and **Sign in**, **Use now**,
  **Rename**, **Copy login**, **Sign out**.
- **Sign-in.** **Add account** (or **Sign in** on a lane) opens a panel that walks the sign-in: **Open the sign-in
  page** (or **Open the code page** with the code shown), a **Paste the code** field and **Send code** where the
  provider shows a code to paste back, **Cancel**, and **Signed in as <name>** when it lands. If you close the
  provider's tab it says so and offers **Open the sign-in page again**. A failure names its reason and offers **Try
  again** where trying again is safe. A sign-in that needs splice to restart reads **Restarting splice to use this
  login**. The route is `POST /api/auth/<command>/login`; [providers-and-accounts.md](providers-and-accounts.md#one-place-to-sign-in-console-accounts)
  covers each provider's steps.
- **Left rail.** **Serving now** (the login, its windows with reset times, **Sessions on it**, **Limit resets**),
  **Today** (requests, spend and API-price value so far today, requests by hour, **Logins at a limit**, **Signed out**)
  and **Coming back** (every login in the order it becomes usable).
- **Right rail.** The providers that are not Claude, each with its requests today, its logins and their limits, and
  any API key splice holds for it shown as **API key · <name>** with **key set** or **no key** (keys are added on
  Providers, never typed here). A provider that signs in with a login has **Add login**. Each provider's **Desktop
  sessions** row shows the harness a Claude Desktop session on it runs on, with **Turn on** or **Turn off** or **Use
  <harness>** where the choice exists, and a link to **Desktop harnesses** on Settings.
- **Composer.** Asks the splice manager (**Ask the manager anything. @ accounts, / commands**).

Live availability: this page reads `GET /api/accounts` every minute and after each act, with `/api/auth/<command>/order`,
`/api/sessions`, `/api/keys` and `/api/economics`. The same availability, by provider and model, is printed by
`splice accounts` and served at `GET /api/accounts/availability`; see
[providers-and-accounts.md](providers-and-accounts.md#account-pools) for pools and
[providers-and-accounts.md](providers-and-accounts.md#pin-a-head-or-a-session-to-an-account) for pins.

### Teams

Each live team is a band. On the left, the team: its name, goal, **Members**, **Working**, **Requests · 7 d**, **API
value · 7 d**, its repo, and the lead's login with the share of its week used. On the right, its members as a map, the
lead first with a wire to each member; a wire shows a button with the number of messages passed between the two today.
Under the bands: **Running, not on a team** (the live sessions bound to no team), **New team** and **Ended teams**.

Press a part to open its panel:

- **A member**: a question waiting on it (answered here), its status, requests, output tokens and API value over 7 days,
  its last message, and settings that save at once: **Role** (Lead, Builder, Reviewer, Cases, Coordinator; naming
  another the lead hands the lead over), **Model** (applies to its next request), **Login**, **Instructions** (sent with
  every request it starts), a **Message** line, **Open in Sessions**, **Start** or **Stop**, and **Remove from team**.
- **The team**: **Name**, **Goal**, **Repo**, **Members** with **Add member** (a running session, or a new session on
  the lead's provider) and **End team**, which stops its sessions and archives it.
- **A message count**: the day's messages between those two members, each with its time.
- **Running, not on a team**: pick sessions, name the team, **Make a team** (the first picked leads).
- **New team**: **Name**, **Repo**, **Model**, **Builders** (1 to 4) and **Create and start**.
- **Ended teams**: each with **Restore**.

Routes: `GET /api/teams`, `/api/teams/<id>/economics` and `/chat`, `/api/teams/<id>/slots/<slot>/screen`; `PUT /api/teams`
(new) and `/api/teams/<id>`, `PUT /api/teams/<id>/sessions`, `PUT /api/teams/<id>/slots/<slot>/instructions`, `POST
/api/teams/<id>/slots/<slot>/start`, `/stop` and `/answer`, and `POST /api/teams/<id>/end`, `/archive` and `/restore`.

### Providers

Every command splice runs is a card, named by its command: provider, status (**Ready**, **N running**, **Stopped**,
**Rate limited <time> ago**, **Payment required**, **Server not reachable**), requests over the last 7 days with a
spark, the median response time, the failure rate and the value at API prices. At the top: **Requests**, **At API
prices**, **Failure rate, 24 h** and **Median response time, 24 h**, with each provider's share of the requests. Local
model servers sit apart under **Local models** with their URL and whether they answer.

Press a card for its panel, in this order:

- **What it needs** (when something is wrong): **Not started**, **Signed out**, **No key**, **Credentials refused**,
  **Command not found**, **Server not reachable**, with its fix (**Start**, **Sign in**, **Add key** or **Replace key**,
  **Restore**, **Check again**).
- **Default model** (new sessions start on it) and **Model mapping** (what `/model opus`, `sonnet`, `haiku` and `fable`
  select).
- **Response time, 24 h** per model (median and 95th percentile), **Last 24 h** and **Last 7 days** figures, and the
  command's **Accounts** with **Open Accounts**.
- **Send the claude command through splice** (On or Off) on the Claude card, where splice has a launcher for it, and
  **Model server** (its URL and whether it answers) on a local one.
- **Context window** per model, **System prompt** (**Append**, **Replace** or **Strip**), **Prices** (per 1M tokens:
  input, output, cached input, saved as the command's own rate card), **Projects** (a system prompt of its own inside
  one project) and **Where it goes** (the provider's address and the command's port, with its version, wire and
  sign-in).
- **Sign-in**, **Shares with Claude Code**, **Behaviours**, **Runs on this computer** and **Test request** (**Send
  one**; it is billed like any request).
- **Logs**: the command's own lines of splice's log, searchable and paged.
- **Restart, stop or remove**: **Restart** (or **Start**), **Stop** and **Remove**, with a line saying how many running
  requests each would cut. Changes that take effect on restart are gathered in the **Restart · N** float.

Every `splice.toml` change here is one `PUT /api/topology` of the whole tree with only that change in it, so the file
and the page never disagree; the default model goes through `PATCH /api/config?head=<command>`. A key is stored with
`PUT /api/keys/<ENV_NAME>` and is never shown again ([Credential locations](providers-and-accounts.md#credential-locations)).

**Add provider** (`providers.html?open=add`) lists the provider types splice can add, each with how it signs in (**Sign
in**, **API key**, or **URL and model** for a local or custom server), then adds the command, signs in or stores the
key, verifies it and saves it (`POST /api/add`, `/api/add/<id>/login`, `/verify` and `/save`). An add left open is
ended on splice. **Compare models** is described below.

### Activity

The window's requests, read-only. The eyebrow names the window and its dates (**Last 7 days · <start> to <end>**); the **Window**
control beside the clock chooses **5 hours**, **7 days** or **30 days** (`?win=5h|7d|30d`, 7 days when absent).

- **Five figures**, each opening a ranked panel: **Requests**, **Output tokens** (with input and the cached share),
  **API value** (with what was paid), **Failed** (with rate limited) and **Sessions** (with the project count).
- **The window by hour** (by day for 30 days): one column per hour, one colour per provider, failures marked under
  each. Hover reads an hour; press one for its panel.
- **Where it went**: **Providers**, **Accounts**, **Models**, **Projects**, **Sessions**, each with its count and top
  three. Press one for a ranked list (by requests, or by API value) and press a row to filter the latest requests to it.
  A project's filter is `?project=<name>`, and likewise `?session=<id>`, `?account=<label>`, `?model=<id>` and
  `?provider=<command>`; one filter at a time shows beside the list with a close button.
- **Latest requests**: **N of the M newest** (the newest 60 of each command), with **Order** (**Newest**, **Highest price**), **Outcome**
  (**All**, **Failed**, **Cancelled**) and **Search** (also `/`), which finds a provider, account, model, project or
  session, or, from three letters, text in the prompts and answers splice kept (**Sent or returned: "..."**).
  `?why=queued|waited|restarted|overloaded|gaveup|resumed|startedover` is the door other pages use to list one cause.

| Column | What it shows |
| --- | --- |
| Time | When the request started; the weekday and time when it is not from today |
| (lamp) | Its ending: green **OK**, grey **Cancelled**, red for **Failed**, **Empty response**, **Rate limited**, **Connection reset**, **Cut by restart** |
| Model | The model, with its provider's colour |
| Session | The session's name, with its project and login (or the matched text for a text search) |
| First token | Time before the first byte came back |
| Duration | Total time, drawn as a bar: waiting, then streaming |
| Output | Output tokens |
| API value | The request priced at API rates |

**One request.** Press a row (its address becomes `activity.html#request=<turn id>`, so it can be shared). The panel
opens with how it ended and when; for a failure, the provider's message or splice's cause; its title; one bar with
**Sent to provider**, **Time to first token** and **Duration**; a token bar; and the facts that apply: **Input
tokens**, **Cached** (with its share), **Cache written**, **Output tokens**, **API value** (**· on your plan** when a plan
paid) and **Paid**, **Waited in line**, **Tokens** (**Counted on the next request** for a round splice cut), **Counts
earlier requests**, **Running when it arrived**, **Provider**, **Account**, **Session**, **Project**, **From** (Claude
Desktop or Terminal), **Request size**, **Retries** and **Compaction**. Two buttons: **Show this session** and
**Full request**.

**Full request** opens the record splice kept, read only when opened: a header row (**Time to first token**,
**Duration**, **Input tokens**, **Output tokens**, **Retries**) and a **Record** switch of **Sent**, **Attempts** and
**Returned**. **Sent** is the model, the client's headers (folded to a count; secrets show **Redacted**) and the **Body**.
**Attempts** lists each try to the provider on one timeline: its host, status, time, why it failed in plain words, its
request headers and **Body**, and its response headers and **Response**. **Returned** is what splice answered the
client: the status, how the reply ended (**Ended its turn**, **Called a tool**, **Reached its output limit** and so on)
and the **Response**. Bodies are trees that open where pressed and load more pages on **Load more**. A request with no
record says why: **Deleted**, **Not saved: prompts and answers are not kept for this command**, **Older than N days** or
**No records**. A record cut at the size limit says **Cut at 16M characters**. What is kept, for how long and how it is
captured is in [interpretability-and-observability.md](interpretability-and-observability.md#traces-and-transcripts).

Routes: `GET /api/perf/turns?head=<command>` (folded totals with `n=1`, the newest rows with `n=60`),
`/api/economics`, `/api/sessions`, `/api/heads`, `/api/heads/retired` (a removed command keeps its history under its own
name, marked **removed**), `GET /api/heads/<command>/trace` (`?turn=<id>&view=outline`), `/trace/document`,
`/trace/search` and `/capture`. How the figures are measured is in
[interpretability-and-observability.md](interpretability-and-observability.md#performance-records).

### Server

Team server mode ([team-server-mode.md](team-server-mode.md)). On a daemon without a `[server]` table the page reads
**Team server mode is not active** and what to add. On a server it shows four counts (**Live keys**, **Healthy
upstreams**, **7d spend**, **Budgets over**) and six panels: **Keys** (**Mint key** for a person's email with an optional
label, the key shown once with **Dismiss**; **Revoke**; **Backup now**), **People & Teams** (**Set person** with team
and in-flight cap, **Set team** with its commands, **Offboard** to revoke every key of a person), **Budgets** (**Set
budget**: person or team, daily USD, which blocks when reached), **Upstreams** (health and requests in flight), **Usage ·
7 d** (by person, team or model) and **Admin audit log**. It reads every five seconds from `/api/server/keys`,
`/budgets`, `/upstreams`, `/usage` and `/audit`, and writes through `POST /api/server/keys`, `DELETE
/api/server/keys/<prefix>`, `DELETE /api/server/people/<email>/keys`, `PUT /api/server/people/<email>`, `PUT
/api/server/teams/<team>`, `PUT /api/server/budgets` and `POST /api/server/backup`. Per-person budgets are separate from
the local daily budgets below; see [team-server-mode.md](team-server-mode.md#budgets-and-usage).

### Settings

Splice drawn as what it is: **Sessions**, a gate per command, **Stalled responses** and **Reasoning display** coming
back, then a row of system parts. Each part shows a live figure; press one for a panel holding only its controls. A
value is picked, never typed, unless it is free text (a folder, a webhook URL, an endpoint). `/` searches every setting
by name, words or key. A dot on a part marks a value changed from splice's default, or one waiting for a restart, and
the **Restart · N** float counts what waits for a restart.

| Part | What its panel holds | Address |
| --- | --- | --- |
| Sessions | **Default effort** (Low, Medium, High, Extra high, Max; `effort`) and **Thinking status line** (`progressLine`) | none |
| Reasoning display | **Detail** (Full, Short, Auto, None; `summary`), **Show in** (Thinking block, Reply, Hidden; `showReasoning`) and **Reuse previous reasoning** (`replayReasoning`) | `settings.html#reasoning` |
| Concurrent requests | One bar per command of today's peak against its limit; **Default limit** and a limit per command (`maxInflight`), **Queue size** (`maxQueued`), **Max request size** (`maxRequestBytes`) | `#gates` |
| Stalled responses | This week's stalls and the four timeouts on one scale: **First response timeout**, **Stalled stream timeout**, **Request timeout** | `#stalls` |
| Usage alerts | **Plan usage refresh** (Off or every 1 to 15 minutes), **Alert threshold** (`usageWarnPct`), **When a budget runs out** (**Alert only** or **Block requests**, `budgetDefaultAction`), **Send alerts to** (**Command** from `splice.toml`, **Desktop**, **Webhook**) with **Send test** | `#limits` or `#alerts` |
| MCP servers | **Server instances** (**Shared** or **Per session**), **Connected harnesses** (**Sync all detected**, **Sync**, **Resync**), **User MCP servers** (**Import all**, **Import**), **Stop idle servers after**, and the list of servers that cannot be shared | `#mcp` |
| Modes | Each mode splice carries: what it adds, the tools it offers, and an **On** or **Off** switch per command | `#modes` |
| Desktop policy | Claude Desktop's policy keys, in the groups the daemon gives, each saved when picked, with **Reset** | `#desktop` or `#desktop-policy` |
| Desktop harnesses | Which program a Claude Desktop session runs on, by model family, with **Reset** | `#harnesses` or `#desktop-harnesses` |
| Storage | **Show conversations in Sessions** (`transcriptView`), **Retention** (**Usage history**, **Conversation backups**, **Full prompts**, **Activity history**, **Agent messages**, **Code mode journal**, **Compaction summaries**, **Request timings**), **Max saved prompt size** | `#storage` or `#data` |
| Projects | **Project folders** (each subfolder is a project) and **Show git branch in status line** | `#projects` |
| Splice | **Version** (**Check**, **Upgrade to <version>**, **Rollback to <version>**), **Restart** (**Restart now**, **Restart when idle**), **Debug logs**, **Files**, **Service** | `#splice` or `#version` |
| Advanced | The rare settings, grouped: ChatGPT response size, **Retry after**, **Upload timeout**, **Idle connection timeout**, **Request memory**, **5-hour token alert**, the MCP limits, **Prometheus metrics** and **OpenTelemetry export** | `#advanced` |

Some notes on how the parts behave:

- A per-command value (default effort, reasoning display, concurrency limit) is a line under the setting with **Back to
  default** and **Add provider** to give another command its own value.
- A shorter retention asks first, saying what it deletes (**Deletes 12 MB · 340 requests**) and saves only on **Delete**.
- Upgrade, rollback and **Restart now** ask first only when running requests would be cut; a daemon that hands over
  finishes answers in progress on its own. An upgrade shows its steps (**Checked**, **Waiting for compactions**,
  **Restarting**, **Serving**).
- Modes: a mode that is on for Claude Desktop alone also gets **Every session** (**Default**, **On**, **Off**); see
  [modes-and-extensions.md](modes-and-extensions.md#turning-a-mode-on-and-off).
- MCP servers: sharing and sync are described in [mcp-hub-and-sync.md](mcp-hub-and-sync.md#mcp-servers-in-settings).
- Desktop policy and Desktop harnesses: the keys, their defaults and the harness choices are in
  [claude-desktop.md](claude-desktop.md#policy-session-import-and-profile-sync) and
  [claude-desktop.md](claude-desktop.md#choose-a-desktop-harness). A change takes effect when Claude Desktop is
  reopened (policy) or splice restarts (a harness change that needs the daemon).
- The settings behind each row, their keys, defaults and environment names are in
  [configuration-reference.md](configuration-reference.md).

Settings reads `GET /api/config`, `/api/heads`, `/api/alerts`, `/api/upgrade`, `/api/mcp`, `/api/mcp/memory`,
`/api/mcp/harnesses`, `/api/kept/stores`, `/api/history`, `/api/projects`, `/api/topology`, `/api/modes`,
`/api/desktop/policy` and `/api/desktop/harnesses`, and writes through `PATCH /api/config` (`?head=<command>` for one
command's own value), `PUT /api/alerts`, `POST /api/alerts/test`, `PUT /api/topology`, `PUT /api/modes/<name>`, `PUT
/api/history`, `PATCH /api/desktop/policy`, `PATCH /api/desktop/harnesses`, `POST /api/upgrade` and `/api/upgrade/check`
and `POST /api/daemon/restart`.

### Suggested tasks and chapters

The `ccd_session` mode ships on for door and head sessions (not Claude Desktop's own sessions). The model can queue an
out-of-scope follow-up, withdraw it, and mark chapter boundaries (`spawn_task`, `dismiss_task`, `mark_chapter`).
Sessions shows them in the open session's right rail:

- **Suggested tasks**: a card per pending task with its title and summary and three buttons. **Do it here** sends the
  task's prompt to this session. **Dismiss** removes it. **Start** asks the daemon to open a new session on the prompt
  in the task's folder (`POST /api/sessions/start`); this build mounts no such route, so **Start** reports a refusal
  (`splice answered 404`) and releases the task. Use **Do it here**.
- **Chapters**: the boundaries the model marked, newest last, each with how long ago; hover one for its summary.

The routes are `GET /api/suggested-tasks` and `GET /api/chapters`, with `POST /api/suggested-tasks/<id>/claim` and
`/resolve` behind the buttons. To turn it off:

```toml
[modes.ccdsession]
on = false
```

Modes in general are covered in [modes-and-extensions.md](modes-and-extensions.md).

### The session reader

The reader that Sessions uses is also served on its own: `/reply-view/` opens a page that lists sessions, and
`/reply-view/index.html?session=<id>` shows one. It draws messages, Markdown replies with highlighted code, tool calls as
one line that opens to input and result, thinking behind a toggle, and a reply that is still being written growing in
place. Its theming hooks and how another host embeds it are in
[`app/src/main/resources/console/reply-view/README.md`](../../app/src/main/resources/console/reply-view/README.md).

## Projects and Compare models

A project is a folder splice found: git repositories under the **Project folders** you set in Settings (each subfolder
is one), and any repository a session ran in. Sessions group their rows by project and worktree, and a session whose
directory belongs to no project reads **No project**. Activity splits the window's requests by project under **Where it
went**, **No project** among them, and pressing a project narrows **Latest requests** to it (`activity.html?project=<name>`).
Providers' **Projects** row gives a command a system prompt of its own inside one project.

**Compare models**, on Providers (`providers.html?open=compare`), sets up to three models side by side. Its rows are
**Provider**, **Input, per 1M tokens**, **Output, per 1M tokens**, **Cached input, per 1M**, **Context window**,
**Median response, 24 h**, **Failure rate, 24 h** and **Requests, 24 h**, with the best figure of each marked. Press a
column and pick its model in **Find a model for column N**; **Add a column** and **Remove a column** change the count.
The first time it opens it picks the three most used models, and it remembers your picks in this browser.

Type a prompt and press **Send** (`Enter` sends, `Shift+Enter` is a new line). The prompt goes to each model once,
through `POST /api/playground`, and **Answers** show side by side with their **Time**, **Cost**, **Tokens in** and
**Tokens out**, the best marked, and a failure first with its reason. The cost is at API rates: your declared rate card
where you set one, else the vendor's published price. A send is a real request: it goes out on that command's own login,
counts against its budget (a send over budget fails as **Over budget**, naming the spend and the limit), and leaves a row
on Activity with no session and no project, which the answer's **Request** link opens. A model on a command that is not
started, or that uses only Claude Code's own sign-in, reads **Can't send**.

## Plan usage in Claude Code

splice passes provider-reported usage into Claude Code's status line, including usage windows, and shows a window's reset
time once it reaches 60%. On Claude heads, the reading comes from the account the pool has selected; without one, it
comes from the carrying login's quota, then from the next selectable login.

| Mark | When |
| --- | --- |
| `⚠` on a rate-limit reading | Once it reaches `usageWarnPct`, 80 by default; `0` turns that early mark off |
| `⚠` regardless of the setting | A reading at 98% or more |
| Plan-window bar yellow / red | 60% / 85%; the bars carry no mark |

The warning is advisory; it does not block requests. `usageWarnPct` is a serving knob (quoted, in `[defaults]`, or on
Settings under **Usage alerts**, or `SPLICE_USAGE_WARN_PCT`):

```toml
[defaults]
usageWarnPct = "80"
```

Subscription heads poll their own provider every five minutes while the daemon is running so usage can appear before the
first turn, using that head's own credential. Settings, **Usage alerts**, **Plan usage refresh** turns it off or sets
the interval (every 1, 2, 5, 10 or 15 minutes):

| Provider | Usage source |
| --- | --- |
| ChatGPT | its usage endpoint |
| Kimi | its usages endpoint |
| Grok | its billing endpoint |
| Muse | the usage in its key-mint response |
| Claude logins splice reads, added accounts included | Anthropic's usage endpoint, each with its own token |

Heads using an API key do not poll, and a login forwarded from Claude Code gets no usage reading. Set
`CLAUDEX_QUOTA_POLL=off` in the daemon's environment to disable polling, then restart the daemon after pending work
finishes; usage can still arrive in each turn's rate-limit headers. `splice usage --json` prints commands, logins and
plan windows as one JSON document. The same readings feed the lanes on Accounts and the **Account headroom** rail on
Sessions. More on the figures is in
[interpretability-and-observability.md](interpretability-and-observability.md#plan-usage-and-soft-warnings).

## Daily budgets

A command can carry a daily budget in dollars with the action **warn** or **block**. No console page sets one (the
Server page's budgets are a team server's, below): edit the file, or have a program use the control API.

The budgets are kept in `budgets.json` in the state directory (`~/.splice/state/budgets.json`), one row per command:

```json
{ "budgets": [ { "head": "claude", "daily_usd": 20.0, "action": "block" } ] }
```

`head` is the command's key. `daily_usd` is the cap in dollars (no row, or `null`, means no budget; a negative number
is refused). `action` is `warn` or `block`; a row from the API with none takes Settings, **Usage alerts**, **When a
budget runs out** (`budgetDefaultAction`, **Alert only** or **Block requests**, `warn` by default). An edit to the file
takes effect within a second, with no restart. A `budgets.json` that does not parse is reported in `unreadable` by the
API, and until it parses again every command runs with no budget, block and warn alike.

`GET /api/budgets` lists every budget with what the command has spent today (`used_usd`, `unpriced_turns`) and when the
budget day rolls over; `PUT /api/budgets` replaces the whole list in the same shape, keeps the previous file as
`budgets.json.bak`, and answers what splice now holds. Both take the management key as a bearer token
([Keys and the control plane](#keys-and-the-control-plane)).

The budget weighs that command's estimated API-rate cost for the day, which starts at local midnight in the daemon's
time zone. Turns on a plan account do not count against it, and a turn on a model with no rate card is counted as
unpriced rather than added in, so the budget can read low.

| Action | What happens when the day's spend reaches the budget |
| --- | --- |
| **Block** | Each new turn on that command is refused. Claude Code shows splice's refusal, which names the spend and the budget and says new turns are refused until midnight, local time. A turn already running finishes. Raising or removing the budget lets the next turn through, and a Compare models send over budget is refused too. |
| **Warn** | Every turn is served. splice writes one line to the daemon log, `[<command>][budget] WARN reached`, once a day for that command, and posts a sentence to the webhook URL saved under Settings, **Usage alerts**, **Webhook**, if there is one. Nothing else announces it: desktop alerts are not delivered, and neither the status line nor the console shows a budget. |

A team server's per-person budgets are separate; see [team-server-mode.md](team-server-mode.md#budgets-and-usage).

## Where a price comes from

A turn is priced with the first of these that exists:

1. The rate card you declared for the model or the command in `splice.toml`. Providers, **Prices** writes it as the
   command's own card, per model, input, output and cached input per 1M tokens.
2. The price the provider's own model list publishes.
3. splice's table of each vendor's published price.

A model with none of the three is counted as unpriced.

The table ships in the build. Once an hour the daemon also fetches it from the project's main branch on
`raw.githubusercontent.com`, so a new model is priced and a changed price is right without waiting for a release. That is
one anonymous request: no token, and nothing about your machine, your accounts or your sessions. A file that does not
read as the table, or is older than the one in use, is ignored. To turn it off:

```toml
[daemon]
refresh_prices = false
```

`splice status` says which table is in use: the copy in the build, or the one fetched, with when it was fetched. Rate-card
keys are in [configuration-reference.md](configuration-reference.md#providers-models-and-prices).

## The splice manager

The composer is the door to one Claude Code session, the splice manager. It runs in `manager/`, a folder inside
splice's global settings folder (the one that holds `splice.toml`, usually `~/.config/splice`), and its job is to help
you run splice: read its status and logs, explain what it sees, change its configuration when you ask, and message
your other sessions for you through Claude Code's own `ListAgents` and `SendMessage`. The composer itself never
messages other sessions. There is one manager: the console resumes it when it exists, or starts it with your first
message.

The routes are `GET /api/manager` (its state, read only: `off`, `resumable` or `live`, its head, its session id, the
heads it could run on and their readiness), `POST /api/manager/start` (`{"head": "<command>"}`; finds, adopts, resumes
or starts it, never a second one) and `POST /api/manager/head` (`{"head": "<command>"}`; moves the running manager to
another head, keeping the conversation, or keeps the head for its next start). Its session, head and your yes are kept in
`manager.json` in the state directory.

Where the composer sends a message to the manager: on Sessions with nothing open and no `@`, and on Accounts always.
If the manager is not running, the composer starts it first, on the head splice has on record for it; the console does
not ask which head. If none is on record, the start is refused and the composer says **The manager did not start: pick
one of the heads the manager offers**. Start it once with the head you want by posting `{"head": "<command>"}` to
`/api/manager/start` with the management key; after that the head is on record and messages need no choice. A start
that has to ask Claude Code something first (folder trust, a permission) answers 202.

### The composer's controls

The composer sits at the foot of Sessions and Accounts. It is always open.

| Control | What it does |
| --- | --- |
| Text box | `Enter` sends, `Shift+Enter` is a new line, `Ctrl+K` or `Cmd+K` focuses it from anywhere on the page |
| `@` | Lists accounts on Accounts, or teams and sessions on Sessions; choosing one inserts its name |
| `/` | Lists the page's commands: **/use**, **/move**, **/signin**, **/rename**, **/order**, **/limits** on Accounts, and **/stop**, **/end**, **/continue**, **/switch**, **/rename**, **/team**, **/help** on Sessions (only Sessions' commands act; Accounts' are words for the manager) |
| Line under the box | Where the message goes (**To the manager**, or **To <session> · <model> · <login>**), and the result of a send for a moment (**Sent**, **Not sent: <why>**, **Stopped**) |
| Send / Stop | The round button sends; while a send is in flight it becomes **Stop** |
| Model and effort button | Opens a picker of the providers' models and **Low**, **Medium**, **High**, **Max** effort. It shows what the page considers current (the open session's model on Sessions) but does not change anything: splice sends only the message text, so change a session's model with **Continue on...** |
| **Ask first** / **Act on its own** | A menu in the same kit; it does not change what the manager is allowed to do, which its permission settings below fix |
| + and drop | Attach file chips to the box; this page sends the text only |
| Mic | Toggles a **Listening** note; no dictation is wired to it |

### Its files and its fence

The installer creates the manager's files in `manager/`: a `CLAUDE.md` with its standing instructions, a
`.claude/settings.json` that fences what it may read and run, and the `splice` skill under `.claude/skills/`.
`splice init` prints where the folder is, and every daemon start refreshes the files from the running release, so an
auto-update brings the new ones. A file you edit is never overwritten: splice keeps your copy and stops updating that
file.

The settings folder one level up holds your secrets: `keys.toml`, `key-ledger.json` and the login tokens under `auth/`
([Credential locations](providers-and-accounts.md#credential-locations)). The manager's messages go to the head you
pick, which can be a hosted provider, so it works one level down, where nothing secret is kept, and Claude Code asks you
before it reaches outside `manager/`, `splice.toml` included. Its settings also deny reads and edits of those files and
of splice's state folder, which holds the management key, and keep Claude Code's default permission mode, so a command
you have not allowed asks you; it is allowed only the read-only splice commands `splice status`, `logs`, `sessions`,
`doctor`, `check-config`, `models`, `version` and `console`. Its instructions tell it never to read, print or send a
key. This is a fence, not a vault: a command you approve can still read what it names.

## Related pages

- [providers-and-accounts.md](providers-and-accounts.md): signing in, account pools, pins and API keys on Accounts.
- [cli-reference.md](cli-reference.md): `splice console`, `splice sessions`, `splice usage` and the control API routes.
- [configuration-reference.md](configuration-reference.md): `[daemon]`, serving knobs and rate cards.
- [modes-and-extensions.md](modes-and-extensions.md): modes, including `ccd_session`.
- [mcp-hub-and-sync.md](mcp-hub-and-sync.md): the MCP servers list on Settings.
- [claude-desktop.md](claude-desktop.md): Desktop policy and harnesses on Settings.
- [peers-and-harnesses.md](peers-and-harnesses.md): sessions that message each other.
- [team-server-mode.md](team-server-mode.md): the server page, per-person keys and budgets.
- [interpretability-and-observability.md](interpretability-and-observability.md): Activity's request record, performance figures and plan usage.
- [disk-and-privacy.md](disk-and-privacy.md): `budgets.json`, `account-pins.json` and the other state files.
- [architecture-and-troubleshooting.md](architecture-and-troubleshooting.md): `splice doctor` and logs.
