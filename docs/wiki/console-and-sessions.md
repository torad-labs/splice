[README](../../README.md) · [Wiki Home](README.md)

# Web Console, Sessions, Usage & Budgets

The console is splice's browser view of your sessions, accounts, providers, the gateway's model list, spend and
settings, served on this machine by the daemon's control plane. Its design is called Night Deck. This page covers opening it, what every page shows and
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

The top bar lists eight pages, in this order. Each is one HTML file served by the control plane, and every page reads
its data from keyed `/api/*` routes:

| Page | Address | What it is for |
| --- | --- | --- |
| Sessions | `sessions.html` | Every running session on a board of teams; open one to read it, answer it, steer it, and see its suggested tasks and chapters |
| Accounts | `accounts.html` | Each login as a lane on a time axis: serving now, when a limit lifts, which needs sign-in; add, order, rename, sign out. The first page |
| Teams | `teams.html` | Teams of sessions as bands: the lead, its members, their week, the messages between them; suggested teams |
| Providers | `providers.html` | Every provider the gateway knows: its status, the models served, its accounts and its week; Add provider (`?open=add`) and Compare models (`?open=compare`); one provider's panel opens with `?provider=<key>` |
| Gateway | `gateway.html` | The door's address, which models each provider advertises on the gateway's model list, the starting models of terminal `claude` and Claude Desktop, and the reasoning defaults |
| Activity | `activity.html` | Requests and spend for the last 5 hours, 7 days or 30 days, where they went, and the latest requests, each opening its full record |
| Server | `server.html` | Team server mode: set it up and start or stop it, then keys, people, budgets, upstreams, usage and the admin audit log |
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

- **Top bar.** The eight page names; the current one is marked. **Server** is always in the bar; on a daemon without
  server mode it opens the setup that turns it on.
- **Need float.** A button beside the bar that appears when something waits on you and says how many: **N need you** on
  Sessions (sessions waiting on an answer), Accounts (logins at a limit or signed out) and Teams (members waiting), and
  **Restart · N** on Settings (saved changes that take effect when splice restarts). Pressing it dims everything else on
  Sessions and Accounts, opens the first waiting member on Teams, and opens the Splice part on Settings.
  On phone-sized Sessions, Teams and Accounts pages this button sits beside Appearance under the tabs.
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

The board shows every running session, one column per team. With nothing open the header counts sessions,
Mod items and model changes that need a decision. **Nothing needs you** means all three counts are zero.

**The board.**

- A column is a team you made, a group the board found, or **Not in a team**. A group is the sessions that share a git
  worktree (**Worktree · project**) or a project (**Project**), two or more of them; a group is a view, not a team
  splice keeps, until you name it or drop a session on it, which makes it a team.
- A column's header carries one lamp in its worst state, the counts (**N need you**, **N stalled**, **N working**, **N
  idle**), a spark of requests over the hour, a strip of states, and a line of what it is doing.
- Every column folds to its header. The chevron at the right of the header folds and unfolds it (its label reads
  **Collapse <name>** or **Expand <name>**), a press anywhere on a folded header unfolds it, and **Collapse** and
  **Folded · N sessions · show** do the same. A column you have not folded or unfolded yourself folds when it is quiet
  (nothing working, stalled or waiting on you). **Collapse groups**, beside the search box, folds every column and
  then reads **Expand groups**, which unfolds them all; it is hidden while a session is open. **Expand all** also
  unfolds every column. Your choice is kept per column in this browser's local storage (`splice.sessions.folded`), so
  it holds across reloads.
- **Project colours.** Each project has an accent colour, one of eight, chosen from the last part of its path with
  case ignored, so `/work/harbor` and `harbor` share a colour, and a project keeps it on Sessions and Teams from one day
  to the next. A column takes the colour of its team's project or repo, else its first member's project, else its
  name, and shows it as a dot before its label; **Not in a team** has none. The project chip in an expanded row, the
  projects under **Ended** in the rail and the bar over the docked composer show the same colour.
- A column's **...** menu: **Message the team**, **Rename** (or double-click the name), **Stop all**, **Move all to a
  model** and **Disband team** (its sessions stay live). **New team** at the end starts an empty one; drop a session on
  it to start a team around that session.
- A row is one session: its lamp, name, state (**Working**, **Needs you**, **Idle**, **Silent**, **In line**, or a stall
  such as **Silent** and **Retrying**), turn count, and a provider dot. A session waiting on you shows **Needs input**
  and its question right on the row, answerable there. The chevron expands a row into the last thing it said, chips
  (model, provider, login, project and worktree, turns, the running request's phase) and three buttons: **Open chat**,
  **Message** (puts `@name` in the composer) and **Stop**. **Expand all** and **Collapse all** do every row.
- A stalled row offers **Switch to <login>** when signed out or **Continue on…** at a limit or repeated provider
  failure. The latter opens the picker; it never chooses another model for you.
- Drag a row to another column to move the session between teams, or a column header to reorder teams; with a row
  focused, `Alt+Left` and `Alt+Right` move it one column. `Enter` or `Space` opens it.
- The search box (**Search names, projects, what they are on**, also `/`) dims rows that do not match and lists ended
  sessions from history that do, under **Ended · matching <text>**.

**The right rail with nothing open** shows the fleet: **Model calls a minute**, **Working now**, **Fleet state** (share of
recorded session minutes over the last hour), **Providers** (sessions by provider), **Account headroom** (the week each login that reports one has
left, and when it resets), **Since you last looked** (finished, started, asked you, got stuck since you last left the board) and
**Ended · N**, ended sessions by project; press one to list them. An ended session opens read-only from its kept
conversation.

**An open session.** Press a row, or open `sessions.html#<session id>`. The header names the team and project, the
session, its model, its login and its state. In a wide window, a directory to the left lists the open session,
then its teammates and other live sessions. Use **more sessions** to see the rest. In smaller windows, teammates
appear as pills above the conversation. Press a name to open that conversation.

- The conversation is drawn by the session reader (below) from the transcript splice reads, and the reply as it is
  written. **Earlier messages · Show** loads older pages. A line **New since you last looked · N** marks what you have
  not seen, and **New messages below** appears when you have scrolled up while more arrives. A reply that is streaming
  follows the end of the conversation only while you are at the end; scrolling up stops it pulling you back down.
- A working line under it says what the session is doing (**Working**, **Thinking**, **Streaming**, **Compacting**,
  **Waiting in line**, **Waiting on you**) with the seconds.
- When the session waits on you, its question sits above the composer as a numbered list, headed **Permission** or
  **Question**. When one call asks several questions, the list shows the one its terminal is on. A permission shows the
  whole prompt its screen shows, the command included; when splice could not read that prompt whole, a line under it
  says to check the terminal first. Press the option or its number (`1` to `9`); an
  option such as "Something else" opens a line to type what to do instead. The answer is pressed in the session's own
  terminal as the key you would have pressed. When the session asks something else by then, or splice refuses the
  answer, the line under the composer says **Not answered: <why>**, words you typed for it are put in the composer, and
  the question can be answered again.
- The steering row: **Message** (focuses the composer), **Redirect** (stops the turn, then sends the words you type in
  **Stop and tell it...**), **Continue on...** (the same session on another provider and model),
  **Switch account...** (another login of its command) and **Stop** (ends the current request and keeps the session).
- If conversations are not being read, the page says **Reading conversations is off. Turn it on in Settings**
  (Settings, Storage, **Show conversations in Sessions**). Other notes: **No transcript**, **Transcript did not load**.

The open session's right rail holds its facts and actions. In a wide window, session details and **Name** move
under the directory, and **Continue on…** opens beside the conversation without covering it. Look for the state
and the **Model**, **Provider** and **Account** rows; **Suggested tasks** and **Chapters** when it has any;
**In this state** (minutes with a known state or request, up to an hour); **Live request** (**Sent**,
**Streaming**, **In line** or **Compacting**, its age and retries); **Activity** (recent requests in five-minute
blocks, or individual request marks on a wide screen before the first five minutes are up); **Context** (its last input against its window); **Turns**, **Started**, **Team**, **Worktree** and
**Folder**. Use **Actions** to move to a team, copy the SendMessage line or end the session while keeping its
conversation. **Rename** only changes the name in this browser.

**Continue on…** uses the terminal gateway list. No per-provider launcher is needed. Opening the picker sends
no prompt. The last input count includes cached tokens once; compare it with the destination's context window.
On a wide screen, **Last request** compares input and output on one scale, with one mark per token for small
requests. The timing bar shows when the first byte arrived within the total request time, when both are known.
**Read from cache** is the part of that input the last request reused, not an estimate for the new model.
Select **Last request** to collapse it.
A smaller window may need compaction, and switching can make the provider read the conversation again at your
plan's expense. Selecting the current model leaves it running. A different selection resumes the session on
that model without sending your original prompt as a new message. For a busy turn, wait until idle, explicitly
stop it and move, or cancel. A pending wait stays in this tab. If the client exits, the tab keeps the choice,
shows how long it waited and offers **Resume in new terminal**. If conversation reading is on, the decision can include an excerpt
of the last exchange already in the tab. **Open conversation** reads the kept conversation without resuming it.
Turning reading off removes the excerpt. The wait won't move a replacement client. If Splice cannot drive the local gateway
session's terminal, **Copy model command** gives you the exact `/model` choice to use inside that session.

Writing to a session, answering it and stopping its prompt work only for a session splice opened in a terminal it
drives; for any other session splice refuses in words and says to do it in the terminal the session runs in. A running
request can still be stopped from the head's side (`POST /api/heads/<command>/turns/<turn>/stop`), which **Stop** uses
when it finds one.

Outside a pending move, ended sessions open read-only. To resume one, use Claude Code's resume in a terminal.

**The composer on Sessions.** With a session open, the composer docks to the foot of the window, lined up with the
conversation column, and a bar above the box reads **Replying to <session>** (or **Viewing ended** for an ended one)
with the session's lamp and its project in the project's colour. A message goes to the open session (the line under the
box reads **To <session> · <model> · <login>**). Type `@` to address a team (`@team-name` reaches every member) or another session: choose it
from the list, or type its whole name, spaces included. When two sessions share a name, choose from the list. When only
some of the sessions a message names take it, the line under the box says which did not and why, and the words are not
put back, so sending again never reaches the others twice. A message that opens with an `@` name no running session or team has is not sent; an `@` later in the text that names nobody is
only words. With nothing open and no `@`, the message goes to the splice manager (**To the manager · N live sessions**). Type `/` for **/stop**,
**/end**, **/continue**, **/switch**, **/rename**, **/team** and **/help**; each acts on the open session. `Enter` sends
and `Shift+Enter` makes a new line. A message goes in as text through `POST /api/sessions/<id>/say`.

**Rows from mods.** A [TypeScript mod](modes-and-extensions.md#typescript-mods) can add rows to the board, read from
`GET /api/sessions?kind=all`. A mod row sits under the session it names, shows its title, status, progress, what it
needs from you and its labels, and carries up to four buttons that call the mod's tools; a button may ask you first or
accept a single-line or multiline reply. Sessions without a mod are drawn as before, and plain `GET /api/sessions` carries no mod rows.
A row is the mod's own claim, shown for display; it does not vouch for the mod.

The routes behind Sessions: `GET /api/sessions` (and `?kind=all` for mod rows), `/api/heads`, `/api/heads/<command>/turns/live`, `/api/teams`,
`/api/perf/turns`, `/api/accounts`, `/api/sessions/history`, `/api/sessions/<id>/screen`, `/transcript` and `/live`; and
for the acts `POST /api/sessions/<id>/say`, `/answer`, `/stop`, `/end`, `/continue`, `/relaunch`, `POST
/api/heads/<command>/turns/<turn>/stop`, `POST /api/auth/<command>/switch`, and the team routes under
`/api/teams`.

### Accounts

The first page. The centre is a time axis: each login is a lane sitting where it becomes usable again, from **now** on
the left through the coming days. A separate zone on the right holds logins that need sign-in or have no reported
return time. The heading reads **When each account is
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
- **The lane's menu (...)** and **Inspect** offer the actions available for that login. **Rename** saves a
  display name (`PUT /api/accounts/names/<ref>`, or `PATCH /api/auth/<command>/accounts/<label>` with
  `{"name":"..."}`). Enter or clicking away saves it; Escape cancels. A background refresh leaves your
  draft alone. **Sign out** removes an owned login in one press. **Move to the top** reorders only
  selectable pool members, not every place listed on screen.
- **Inspect** (press a lane): the login, each limit window with its reset time, **Limit resets** (**Use one**, then a
  confirmation that says what it clears and that it cannot be undone, **Reset now** or **Cancel**; `GET` and `POST
  /api/auth/<command>/resets` and `/reset`), **Sessions on it**, **Moved onto it today**, and **Sign in**, **Use now**,
  **Rename**, **Copy login**, **Sign out** where supported.
- **Sign-in.** **Add account** (or **Sign in** on a lane) opens a panel that walks the sign-in: **Open the sign-in
  page** (or **Open the code page** with the code shown), a **Paste the code** field and **Send code** where the
  provider shows a code to paste back, **Cancel**, and **Signed in as <name>** when it lands. If you close the
  provider's tab it says so and offers **Open the sign-in page again**. A failure names its reason and offers **Try
  again** where trying again is safe. A sign-in that needs splice to restart reads **Restarting splice to use this
  login**. The route is `POST /api/auth/<command>/login`; [providers-and-accounts.md](providers-and-accounts.md#one-place-to-sign-in-console-accounts)
  covers each provider's steps.
- **Account summary.** **Serving now** shows the login, its windows with reset times, **Sessions on it** and
  **Limit resets**. Today's requests are broken down by hour, with spend and API-price value. **Availability**
  counts usable, limited and signed-out logins. A limit on one model doesn't by itself block the login.
  With one serving login, a wide screen pairs its controls with today's requests on the provider. Point at
  an hour or use the arrow keys on the chart. An hour that couldn't be read isn't counted as a quiet hour.
  **Coming back** lists waiting logins by return time. If a time is missing or a login needs sign-in, the
  list is headed **Needs attention**.
- **Provider comparison.** In a wide window this sits below the timeline; in a smaller one it's the right rail.
  It shows the providers other than Claude, each with its requests today, its logins and their limits, and
  any API key splice holds for it shown as **API key · <name>** with **key set** or **no key** (keys are added on
  Providers, never typed here). Multi-login providers have **Add login**. Each provider's **Desktop
  sessions** row shows the harness a Claude Desktop session on it runs on, with **Turn on** or **Turn off** or **Use
  <harness>** where the choice exists, and a link to **Desktop harnesses** on Settings.
  Select a provider name to open its settings. On wide screens a shared, fixed harness appears once.
- **Composer.** Asks the splice manager (**Ask the manager anything. @ accounts, / commands**).
  If the saved model cannot start, **Send with** lists alternatives above the unsent draft. Pick one to
  send the draft, or choose **Keep editing**.

Live availability: this page reads `GET /api/accounts` every minute and after each act, with `/api/auth/<command>/order`,
`/api/sessions`, `/api/keys` and `/api/economics`. The same availability, by provider and model, is printed by
`splice accounts` and served at `GET /api/accounts/availability`; see
[providers-and-accounts.md](providers-and-accounts.md#account-pools) for pools and
[providers-and-accounts.md](providers-and-accounts.md#pin-a-head-or-a-session-to-an-account) for pins.

### Teams

Each live team is a band. On the left are the name, goal, numbered seats, repo and lead's login. **Last 7 days**
compares requests, output tokens and API value across teams. **No requests** is a quiet week; **Usage unavailable**
means Splice couldn't read it. On the right, match the seat numbers to members on the map, starting with the lead.
The wire to each member shows how many messages the two passed today.
A band whose team has a repo shows the repo with a dot in the project's colour, the same colour Sessions gives it
([Sessions](#sessions)). Under the bands: **Suggested teams** (below), then **Running, not on a team** (the live
sessions bound to no team), **New team** and **Ended teams**. In a wide window the editor and model list open
beside the board. The list compares each reported context window with the largest in that list. When all
the windows are the same, their size appears once above the choices.

**Suggested teams.** The page proposes up to four teams it reads from your sessions and from the projects splice found
(`GET /api/projects`). It works them out in the browser on every read, from sessions on no team; apart from a shared
worktree, it skips a repo a team already has. A suggestion is one of four kinds, and the cards are ordered by a score
that weighs sessions working now, worktrees and session counts:

| Suggestion | When it appears | Its members |
| --- | --- | --- |
| A project | Two or more live sessions on no team share the project, or live sessions sit in two or more of its worktrees | Those sessions |
| A shared worktree | Two or more live sessions on no team share one worktree (not the repo's root) of a project not already suggested | Those sessions; the team is named after the worktree's folder |
| Co-active repos | Two or more repos each have exactly one live session on no team, working now or active in the last 30 minutes; repos under one parent folder are grouped first, up to four | Those sessions; the team is named `<repo>-<repo>`, or `<parent folder>-cross` for three or four |
| A busy project with no team | Three or more sessions in the last seven days, or two or more worktrees | Its live sessions on no team and a new **Builder** slot, or with none live a new **Lead** and **Builder**, on the command (and model) used most there |

A project's suggestion takes the project's name, or `<name>-team` when a team already has that name; a suggestion whose
name a team already holds is left out. Members are ordered for the lead: a session named like the project or ending in
`-lead` first, then those working, then by name.

Each card shows the project with its colour, the proposed name, why it is suggested (for example **2 active worktrees ·
1 working now · 5 sessions this week**), up to six member chips with their provider's colour (and **+N** past six),
and two buttons. **Create team** makes the team (`PUT /api/teams`) with the first member leading, then binds the
running sessions to it (`PUT /api/teams/<id>/sessions`); a new **Lead** or **Builder** slot is started from that
member's panel. **Dismiss** hides the card; dismissals are kept in this browser's local storage
(`splice.teams.dismissed-suggestions`), and **Show N dismissed** brings them all back.

Press a part to open its panel:

- **A member**: a question waiting on it, with the command a permission is for (answered here as on Sessions; a refused
  answer says why, and words typed for it move to **Message**), its status, its share of the team's weekly usage
  (a solo member's usage is already on the board),
  its last message, and settings that save at once: **Role** (Lead, Builder, Reviewer, Cases, Coordinator; naming
  another the lead hands the lead over), **Model** (applies on the next start, not to a running session), **Login**, **Instructions** (sent with
  every request it starts), a **Message** line, **Open in Sessions**, **Start** or **Stop**, and **Remove from team**.
- **The team**: **Name**, **Goal**, **Repo**, **Members** with **Add member** (a running session, or a new session on
  the lead's provider) and **End team**, which stops its sessions and archives it.
- **A message count**: the day's messages between those two members, each with its time.
- **Running, not on a team**: pick sessions, name the team, **Make a team** (the first picked leads).
- **New team**: **Name**, **Repo**, **Model**, **Builders** (1 to 4) and **Create and start**.
  The lead and builders start with the chosen gateway model. Pin a login only if you want one particular
  account. If one start fails, open that saved member, change the model or login if needed, and press **Retry start**.
  Other members keep running. To move a running member, use **Continue on…** in Sessions. Desktop-only models are
  not terminal launch targets.
- **Ended teams**: each with **Restore**.

Routes: `GET /api/teams`, `/api/sessions`, `/api/accounts`, `/api/projects`, `/api/teams/<id>/economics` and `/chat`,
`/api/teams/<id>/slots/<slot>/screen`; `PUT /api/teams`
(new) and `/api/teams/<id>`, `PUT /api/teams/<id>/sessions`, `PUT /api/teams/<id>/slots/<slot>/instructions`, `POST
/api/teams/<id>/slots/<slot>/start`, `/stop` and `/answer`, and `POST /api/teams/<id>/end`, `/archive` and `/restore`.

### Providers

Every provider the gateway knows is a card: its name, how many of its models the gateway serves, its status, its requests
over the last 7 days with a spark, their value at API prices, and the last 24 hours' median response time and failure
rate. The status is **Ready**, **Needs sign-in**, **Not served**, **Could not start**, **Server not reachable**, or the
plan window that is full (**Plan window full (5h)**). At the top: **Requests**, **At API prices**, **Failure rate, 24 h**
and **Median response time, 24 h**, with each provider's share of the requests. Local model servers sit apart under
**Local models** with their URL.

Press a card for its panel (`providers.html?provider=<key>` opens it), in this order:

- **What it needs**, when it is not signed in: **No key**, with a field and **Save key**, or **Signed out**, with
  **Sign in**.
- **Through the gateway**: how many of its models are served and their names, the state of its account, why it is not
  ready when it is not, and **Open Gateway**.
- **Left out of requests**, once a turn ran without a request field splice does not know: each field, how many turns since
  splice started, and the setting that refuses such turns instead, with **Open Settings**.
- **Accounts**: its logins with their plans, and **Open Accounts**.
- **Send the claude command through splice** (On or Off) on a Claude provider, where splice has a launcher for `claude`.
- **Last 24 h** (requests, failures with their commonest causes, time to first token, cache hit rate) and **Last 7 days**
  (requests, rate limits, and the value at API prices or what was spent).
- **Model server** (its URL and whether it answers) on a local one.

A key is stored with `PUT /api/keys/<ENV_NAME>` and is never shown again
([Credential locations](providers-and-accounts.md#credential-locations)).

The panel does not change how a provider is configured. That is done here:

| To change | Where |
| --- | --- |
| Which of its models are listed, and the model new sessions start on | The [Gateway](#gateway) page |
| The model each Claude tier runs, the context window and the system prompt | `model_slots`, `context_window` and `system_prompt` under [`[providers.<key>]`](configuration-reference.md#providers-models-and-prices) |
| One model's price or context window | `rates` and `context_window` on its [`[[providers.<key>.models]]`](configuration-reference.md#providers-models-and-prices) row |
| A system prompt of its own inside one project | `[projects."<root>".heads.<key>]`; see [Standing system prompts](configuration-reference.md#standing-system-prompts) |

**Add provider** (`providers.html?open=add`) lists the provider types splice can add, each with how it signs in (**Sign
in**, **API key**, or **URL and model** for a local or custom server), then adds the command, signs in or stores the
key, verifies it and saves it (`POST /api/add`, `/api/add/<id>/login`, `/verify` and `/save`). An add left open is
ended on splice. **Compare models** is described below.

### Gateway

The gateway is splice's door (`/door`), the one address terminal `claude` and Claude Desktop reach every provider
through ([door-and-launchers.md](door-and-launchers.md#how-the-door-works)). Open **Gateway** in the top bar, or
`gateway.html`. The page chooses which models each provider advertises on the door's model list, which model new
terminal and Desktop sessions start on, and the reasoning defaults. The eyebrow reads **N of M models served · K
providers**, with how many could not start, and the lamp reads **Serving**, **No models served**, **Loading** or **Not
answering**. Until the daemon's providers are up,
every route answers 503 (`splice gateway: the door opens once the daemon's providers are up`) and the page says so.

**The overview strip**, four figures:

| Figure | What it shows |
| --- | --- |
| **Door endpoint** | The door's address with **Copy**, and the control port |
| **Models served** | Served of discovered models, with **All discovered models**, **Latest per family (default)** when every provider is on Latest only with no model switched, or **Filtered live on /door/v1/models** |
| **Terminal claude** | **Gateway door** or **Legacy head**, whichever `claude` runs on (a **Door** or **Head** pill), and its starting model |
| **Claude Desktop** | **On** or **Off**; a pill for seatd (**seatd <version>** or **without seatd**; when Desktop is on, the card also lists the unavailable Code features) and, when Desktop is **On**, one for the Code-tab wrapper (**Wrapper current**, **Wrapper partial**, **Other wrapper**, **Wrapper not installed**, **Wrapper unreadable**; hover it for the detail) |

**Subscription & provider models.** One card per provider: those the door serves, those only Claude Desktop runs, and
those left out (signed out or otherwise unusable). A card shows the provider's colour, its name and key, how it signs
in (**Claude login**, **API key**, **Subscription**, **Desktop only**), its state (**Ready**, **Plan window full (5h)**
or **(7d)**, **Needs sign-in**), **N / M served** and the serving mode. A left-out provider lists no models, gives the
reason, and offers **Open Accounts** when it needs a sign-in. A provider the gateway could not start reads **Could not
start** with why; splice tries it again when it restarts.

The serving mode is a three-way switch per provider:

| Mode | Wire value | What the model list advertises for the provider |
| --- | --- | --- |
| **Latest only** | `latest` (the default for every provider) | The newest version of each model family, plus every model you assigned to a tier slot (`model_slots`), the provider's `pinned_model`, and, on a provider that does not sign in with a login, every model you declared in `splice.toml` |
| **All** | `all` | Every model discovered for the provider |
| **Off** | `none` | None of the provider's models |

How the list is built from the providers' catalogs, and which model counts as the newest of a family, is in
[door-and-launchers.md](door-and-launchers.md#one-model-list-and-tier-aliases).

**Show models** opens a provider's model list and **Collapse** closes it; a provider with switched models, one with 12 models
or fewer, and every provider while the filter holds text open on their own. Each model row shows its name, a **Latest**
pill when Latest only would serve it, the id a client selects it by, its context window (`200k`, `1M`) and a switch.
Pressing a model's switch serves or hides that one model and leaves the rest and the mode as they were, so a new model the
provider brings out still joins the list. On a provider that is **Off**, switching one model on puts it on **Latest only**
with its other models hidden. Changing to another mode clears the provider's switched models; pressing the mode it is
already on does nothing.

The toolbar above the cards:

- **Filter models or providers...** matches a provider's name or key, or a model's name, id or selector.
- **All**, **Served only**, **Hidden only** narrows the rows by whether each model is served.
- **Refresh models** asks every provider for its model list again now.
- **Reset all to Latest** puts every provider back on Latest only and clears every saved choice.
- **Serve all models** puts every provider, including those only Desktop runs and those left out, on All.
- **Preview /door/v1/models** opens the list as the door serves it now (each id and display name); **Close** or **Hide
  /door/v1/models** closes it.

A change takes effect at once with no restart, and a note above the toolbar says what changed (for example **ChatGPT
set to Off**) or why it was not saved. The choices are kept in `gateway-models.json` in the state directory (`~/.splice/state/gateway-models.json`);
a provider on Latest only with no switched model has no entry. The same filter applies to Claude Desktop's list (`/desktop/v1/models`), and
splice republishes Desktop's configuration after each change; Desktop reads it when it is reopened. Hiding a model
only takes it off the list: a session or script already using it keeps working.

**Default models & gateway behavior.**

| Row | Control | What it sets |
| --- | --- | --- |
| **Terminal claude starting model** | A model, or **Auto (gateway default)** | The model new terminal `claude` sessions on the door start on, chosen from the served models of providers the door runs; the line under it says where the current one comes from |
| **Claude Code Desktop starting model** | A model, or **Auto (gateway default)** | The model listed first when Claude Desktop opens, from every served model; applied once the Desktop gateway is on |
| **Default effort** | **Auto (model default)**, `none`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max` | The `effort` setting; takes effect after splice restarts |
| **Reasoning display** | `text`, `thinking`, `off` | The `showReasoning` setting |
| **Reasoning summary** | `detailed`, `concise`, `auto`, `none` | The `summary` setting |
| **Reasoning replay** | **On**, **Off** | The `replayReasoning` setting |
| **Mirror reasoning** | none: it reads **Off (locked)** | Shown only; splice keeps it off |

A starting model that is no longer served still shows in its list, marked **(hidden)**. A starting model splice cannot
run is refused with the reason. The four reasoning rows are the same settings as Settings' **Sessions** and **Reasoning
display** parts; a saved row says **applied live**, or **saved — takes effect after splice restarts** for effort. Under
the panel, links open **Claude Desktop Policy** (`settings.html#desktop`), **Splice Mods** (`settings.html#modes`),
**Accounts** and **Team Server Mode** (`server.html`).

The page reads `GET /api/gateway` every five seconds. It writes through three routes, each answering the page's
full state again:

| Route | Body | What it does |
| --- | --- | --- |
| `PATCH /api/gateway/models` | `{"provider": "<key>", "mode": "latest"\|"all"\|"none", "enabled_ids": [...], "disabled_ids": [...]}` (both lists optional: models added to `latest`, and models hidden from `latest` or `all`), or `{"providers": {"<key>": {"mode": ...}, ...}}`, or `{"preset": "latest"\|"all", "provider_keys": [...]}` | Sets the serving mode of one provider, several, or all (`preset` without `provider_keys` is every provider) |
| `POST /api/gateway/refresh` | none | Asks every provider for its model list again and republishes the catalog |
| `PATCH /api/gateway/defaults` | Any of `terminal_starting_model`, `desktop_starting_model` (a model or `null` for the default), `effort` (a word or `null`), `reasoning_summary`, `show_reasoning`, `replay_reasoning`, `mirror_reasoning` | Sets the starting models and the reasoning settings; the answer lists in `restart_required` the settings that wait for a restart |

A body that is not a JSON object, a mode or field of the wrong type, an unknown default or a refused value answers 400
with `error` (and `rejected` for refused settings).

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
paid) and **Paid**, **Speed** (**Standard**, **Fast** or **Ultrafast**, with **asked for …** when it was served at
another; only where the provider names one), **Waited in line**, **Tokens** (**Counted on the next request** for a round splice cut), **Counts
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

Team server mode ([team-server-mode.md](team-server-mode.md)) serves a team from this machine with personal keys,
budgets and pooled upstreams. The page sets it up, starts and stops it inside the running daemon, and runs it. Every
five seconds it reads `GET /api/server/status`, which answers 200 whether server mode is on or not, and, while it runs,
the dashboard's routes. The lamp reads **Serving**, **Stopped**, **Not configured** or **Not answering**.

**When server mode is not running** the page shows three parts.

1. **The heading card.** **Serve a team from one Splice gateway** when `splice.toml` has no `[server]`, or **Team
   server is configured and stopped** with a **Start Server** button when it has one. Under it, why it is not running:
   not configured yet, configured but stopped, the start failure (`server mode did not start on <address>: <why>`),
   `splice.toml` not parsing, or the share conflict below.
2. **Readiness.** **Share mode check** says whether LAN sharing (`[share]`) is on: server mode cannot run beside it,
   and every start button is disabled until you run `splice share off`. It also shows the path of `splice.toml`.
   **Servable commands · N ready** counts the commands that can be served to a team (API-key or self-hosted
   providers) and lists each one that cannot, with a **Personal plan** badge and the reason: a personal plan login,
   which is licensed for one person; the name `server`, which is reserved; a provider not declared under
   `[providers]`; a command shared by more than one head; or a command named like a different provider. With none
   ready, **Open Providers** takes you to add one.
3. **Configure & start Team Server** (**Server configuration** once configured), the form:

| Field | What it sets |
| --- | --- |
| **Listen address** | `listen`; filled with what `splice.toml` holds, else `0.0.0.0:3443`, with the presets **0.0.0.0:3443 · LAN / proxy** and **127.0.0.1:3443 · Loopback proxy** |
| **Commands to serve** | `commands`; a box per servable command with its provider, wire and sign-in; the configured ones are ticked, else the first servable one |
| **Admin emails (optional)** | `admins`, comma-separated: who may call `/server/api/*` and scrape `/server/metrics` |
| **Drain timeout (seconds)** | `drain_seconds`, 0 up to the maximum the server allows (900 unless configured), 60 by default: how long running team turns get to finish at a stop or restart |
| **Direct TLS — optional if behind Caddy/nginx** (folded) | `tls_cert` (the certificate chain, PEM) and `tls_key` (an unencrypted PKCS#8 PEM private key) |

Beside the form, **Live [server] TOML preview** shows the `[server]` table the form will write, redrawn as you type,
with **Copy TOML**. Three buttons act on it:

- **Configure & Start Server** writes the table and starts server mode.
- **Save config only** writes the table and leaves server mode as it is.
- **Start Server** (once configured) starts server mode from what `splice.toml` holds.

A refused configuration lists each finding as `<path>: <message>` under the buttons; a success says **Configured and
serving on <address>** or **Configuration saved to splice.toml.**

`POST /api/server/configure` takes `{"listen", "commands", "admins"?, "tls_cert"?, "tls_key"?, "drain_seconds"?,
"start"?}`. It checks the requested `[server]` table with splice's own configuration checks and answers 400 with
`error` and `findings` (`path`, `message`) when any fails. Otherwise it writes only `[server]` into `splice.toml`,
patching the file so the rest of it, comments included, stays as it was, and refusing the write if the file changed
since it was read. A field you leave out keeps its value; `listen` and `commands` replace theirs. With `start` true,
the default, it then starts server mode inside the running daemon: the daemon does not restart, and the answer is
`{"configured": true, "started", "running", "restart_required", "reason", "listen"}`. Only a daemon that cannot start
server mode in place answers `restart_required: true` with `restart splice to start team server mode`.

`POST /api/server/start` reads `splice.toml` again and starts server mode from it. If server mode is already running it
drains it first and starts it again, which is what **Restart server** does. It answers 409 with `share_conflict: true`
when `[share]` is on, 400 when there is no `listen` or the table has findings, and 409 with `error` when the listener
cannot open (a port another program holds, a PEM that is not a certificate). `POST /api/server/stop` drains the running
turns and closes the listener without stopping the daemon; it answers `{"stopped": true, "running": false}`, with the
reason `server mode is not running` when it was not.

**When server mode is running** the page is the operator's dashboard.

- **The live bar**: the server's address (`http://` or `https://`, with `0.0.0.0` shown as `localhost`) and **Copy
  URL**, a pill per served command, **Direct TLS** or **HTTP / proxy TLS**, and **Drain Ns**; then **Team onboarding**,
  **Backup now** (`POST /api/server/backup`, then **Backed up N files**), **Restart server** and **Stop server**.
  **Team onboarding** opens three snippets to hand to people, each with **Copy**: **Splice CLI (recommended)** (`splice
  login <address> --key-stdin` and `splice remote add <address>`), **Claude Code direct** (`ANTHROPIC_BASE_URL` set to
  `<address>/<command>`) and **OpenAI-compatible SDK** (`OPENAI_BASE_URL` set to `<address>/<command>/v1`); see
  [team-server-mode.md](team-server-mode.md#the-laptop-side).
- **Four counts**: **Live keys**, **Healthy upstreams**, **7d spend** (the total of the usage panel) and **Budgets
  over**. A count whose read failed shows **—**, and its panel says what could not be read and why.
- **Keys**: **Mint key** for a person's email, with an optional label and expiry (such as `90d`); the key is shown once
  as **New key (shown once)** with **Copy** and **Dismiss**. **Import key** switches the form to admitting a key issued
  elsewhere by its hash: email, prefix, SHA-256 hex (64 characters), and optional **Team** and **Device**, then
  **Import hash** (`POST /api/server/keys/import`; a prefix or hash already held answers 409). Each key row shows the
  person, prefix, label, device, source, last use and **Revoke** (or **Revoked**). The import format is in
  [team-server-mode.md](team-server-mode.md#key-format-and-import).
- **People & Teams**: **Set person** (email, **Team**, **Upstream**, **In-flight**, **RPM** and **TPM** caps), **Set
  team** (its commands, comma-separated), and each person with active keys, with **Offboard**, which revokes all of
  them.
- **Budgets**: **Set budget** for a person or team, with **Daily USD**, **Monthly USD** or both, and `block` or `warn`;
  each budget shows today's and the month's spend against it, a meter, and **Over** or **Within**.
- **Upstreams & Availability**: a **Dynamic** badge naming the providers whose upstream list splice polls from
  `[server.upstreams.<provider>]`
  ([team-server-mode.md](team-server-mode.md#upstream-addresses-that-change-while-the-server-runs)), the external state when one is configured (`up`, `starting` or `off`, with until when and its message or last
  error), and each upstream with its health, address and requests in flight.
- **Usage · 7 d**: by **person**, **team**, **model** or **command**; each row shows the group's key, requests, tokens
  (with the cached share) and cost.
- **Admin audit log**: the latest 50 admin actions, newest first, each with its target, actor and time.

The dashboard reads `GET /api/server/keys`, `/budgets`, `/upstreams`, `/usage?by=<person|team|model|command>&since=7d`
and `/audit?tail=50`, and writes through `POST /api/server/keys`, `POST /api/server/keys/import`, `DELETE
/api/server/keys/<prefix>`, `DELETE /api/server/people/<email>/keys`, `PUT /api/server/people/<email>`, `PUT
/api/server/teams/<team>`, `PUT /api/server/budgets` and `POST /api/server/backup`. These answer 409 while server mode
is not running. Per-person budgets are separate from the local daily budgets below; see
[team-server-mode.md](team-server-mode.md#budgets-and-usage).

`GET /api/server/status` answers:

| Field | Meaning |
| --- | --- |
| `enabled` | `splice.toml` has a `[server]` table |
| `running` | Server mode is serving now |
| `reason` | Why it is not running, or `null` |
| `listen`, `tls`, `tls_cert`, `tls_key`, `commands`, `admins`, `drain_seconds`, `drain_max_seconds`, `key_prefix` | The configured values |
| `backup_configured` | A backup destination is set |
| `share_conflict` | `[share]` is on, so server mode cannot run |
| `eligible_commands`, `ineligible_commands` | Each command with `name`, `provider`, `dialect`, `kind` (`head` or `provider`) and `auth_kind`; an ineligible one also has `reason` |
| `state` | The external upstream state (`state`, `until`, `message`, `last_error`, `last_checked`) while running, else `null` |
| `dynamic_upstreams` | Providers with a `[server.upstreams.<provider>]` table, whose upstream list splice polls |
| `config_path` | The `splice.toml` the page edits |

### Settings

Splice drawn as what it is: **Sessions**, a gate per command, **Stalled responses** and **Reasoning display** coming
back, then a row of system parts. Each part shows a live figure; press one for a panel holding only its controls. A
value is picked, never typed, unless it is free text (a folder, a webhook URL, an endpoint). `/` searches every setting
by name, words or key. A dot on a part marks a value changed from splice's default, or one waiting for a restart, and
the **Restart · N** float counts what waits for a restart.

| Part | What its panel holds | Address |
| --- | --- | --- |
| Sessions | **Default effort** (Low, Medium, High, Extra high, Max; `effort`), **Thinking status line** (`progressLine`) and **Leave out unknown request fields** (`leaveOutUnknownFields`): off refuses a turn whose request carries a field splice does not know | `#sessions` |
| Reasoning display | **Detail** (Full, Short, Auto, None; `summary`), **Show in** (Thinking block, Reply, Hidden; `showReasoning`) and **Reuse previous reasoning** (`replayReasoning`) | `settings.html#reasoning` |
| Concurrent requests | One bar per command of today's peak against its limit; **Default limit** and a limit per command (`maxInflight`), **Queue size** (`maxQueued`), **Max request size** (`maxRequestBytes`) | `#gates` |
| Stalled responses | This week's stalls and the four timeouts on one scale: **First response timeout**, **Stalled stream timeout**, **Request timeout** | `#stalls` |
| Usage alerts | **Plan usage refresh** (Off or every 1 to 15 minutes), **Alert threshold** (`usageWarnPct`), **When a budget runs out** (**Alert only** or **Block requests**, `budgetDefaultAction`), **Sessions stopped by a limit** (**Only list the rest**, **Wake** or **Off**, `sessionWake`), **Send alerts to** (**Command** from `splice.toml`, **Desktop**, **Webhook**) with **Send test** | `#limits` or `#alerts` |
| MCP servers | **Server instances** (**Shared** or **Per session**), **Connected harnesses** (**Sync all detected**, **Sync**, **Resync**), **User MCP servers** (**Import all**, **Import**), **Stop idle servers after**, and the list of servers that cannot be shared | `#mcp` |
| Splice Mods | A full-window list of every mode splice carries, with its tools and hooks, a switch for every session and a switch per command; see [The Splice Mods window](#the-splice-mods-window) | `#modes`, `#mods` or `#splice-mods` |
| Claude Code Desktop Policy | Claude Desktop's policy keys, in the groups the daemon gives, each saved when picked, with **Reset** | `#desktop`, `#desktop-policy` or `#claude-code-desktop-policy` |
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
  **Restarting**, **Serving**). A failed or interrupted run instead shows when it started, the reason or last output, the current version and **Try again** or the specific decision requested. **Show output** expands the run log. The button keeps the requested upgrade version or rollback.
- MCP servers: sharing and sync are described in [mcp-hub-and-sync.md](mcp-hub-and-sync.md#mcp-servers-in-settings).
- Claude Code Desktop Policy and Desktop harnesses: the keys, their defaults and the harness choices are in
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

#### The Splice Mods window

The console calls splice's modes **Splice Mods**, and one of them a mod. They are the modes of
[modes-and-extensions.md](modes-and-extensions.md#what-is-what), built in or installed from an external archive, and
`GET /api/modes` lists them. The part on Settings shows how many are on of those that are not starter templates, with
**Tools & hooks Splice adds to a session** (or **Tools & hooks Splice adds · N templates**). Pressing it, or opening
`settings.html#modes`, opens a window over the page; **Close**, `Escape` or pressing the part again closes it, and `/`
puts the cursor in its filter.

The header shows **Splice Mods**, **N of M on** with the number of starter templates, and **Filter mods, tools, or
hooks**, which matches a mod's display name, name, summary or kind, its tools' names and descriptions, and its hook
moments. The window lists the mods in two groups, each sorted by display name:

- **Splice Mods**, "Active capabilities Splice adds to sessions", with **N of M on**.
- **Starter Templates**, "Developer scaffolding and copyable examples · skipped by Enable all": the `template` and
  `templateapp` modes ([modes-and-extensions.md](modes-and-extensions.md#starter-templates)).

A mod's display name comes from splice (`display_name` in `GET /api/modes`, with `is_template` marking a template):

| Mode | Display name |
| --- | --- |
| `ccdsession` | Claude Desktop Sessions |
| `gather` | Context Gatherer |
| `tableapp` | Interactive Tables |
| `visual` | Visual Stage |
| `template` | Door Mod Template |
| `templateapp` | MCP App Mod Template |
| any other | Its name split at underscores, dashes and lowercase-to-uppercase changes and capitalized, with `mcp`, `ui`, `api`, `ccd`, `cli`, `id`, `sql`, `url`, `http` and `sse` in capitals (`my_mcp_tool` reads **My MCP Tool**) |

Each mod is a card: a lamp, the display name, badges, a state, its summary, a line naming its kind (**Answered inside
Splice** or **MCP server**) and the callers it is never offered to, then **Tools · N** (each tool by the name the
model sees and its description) and **Lifecycle hooks · N** (each **Hook · <moment>** with its worker, timeout and
whether a failure lets the turn through, `open`, or stops it, `closed`), or **No tools or hooks**.

| Badge | Means |
| --- | --- |
| **Request Lifecycle** and **Hooks-only** | The mod offers no tools and acts only through its door hooks ([modes-and-extensions.md](modes-and-extensions.md#a-request-lifecycle-only-mode)) |
| **MCP App** | An mcp mode that also serves `ui://` pages |
| **MCP Server** | An mcp mode |
| **Door Tools** | A door mode: its tools are answered inside splice |
| **External** | Installed from an external mod archive ([modes-and-extensions.md](modes-and-extensions.md#install-an-external-mode)) |
| **Starter Template** | One of the starter templates |
| A hook moment | One badge per door hook the mod declares, named by its moment |

| State | Means |
| --- | --- |
| **On** | On for every session and on every command that offers it |
| **Desktop only** | On only for Claude Desktop, by its manifest's `on_for` |
| **Custom** | On for some commands or callers and off for others |
| **Off** | Off everywhere |
| **Blocked** | It cannot be turned on, with the reason in a callout: **Server name taken by your MCP server** (one of your own MCP servers uses the mode's server name, and keeps it), **Disabled for all callers ([callers] off)**, or **Never offered on any provider or caller** |

The controls on each card:

- **All sessions**, **Off** or **On**, for a mod whose manifest has no `on_for`: turns it on or off for every session,
  and clears any command's own value so every command that offers it follows. Neither is marked while it is on for
  some commands only.
- **Every session**, **Default**, **On** or **Off**, for a mod whose manifest puts it on for some callers alone (such as
  Claude Desktop), with what Desktop and the terminal get now and what the default is; see
  [modes-and-extensions.md](modes-and-extensions.md#turning-a-mode-on-and-off).
- **By provider** (**In the terminal, by command** for an `on_for` mod): one row per command with **On** and **Off**. A
  command with a value of its own reads **Override**; a command the manifest never offers the mod on reads **Never
  offered on this command**, and a blocked mod's rows read **Unavailable**.

Every switch saves at once through `PUT /api/modes/<name>`, which writes `[modes.<name>]` in `splice.toml`, and the
next request follows it with no restart. A command's switch sends `{"heads": {"<command>": true|false}}`, or `null`
when the value matches every session's, which clears the override. The two session switches send `{"on": ...}`, and
**All sessions** adds `null` for each command's override.

**Enable all Splice Mods**, at the top of the window, is one **Off** / **On** switch for every mod in the **Splice
Mods** group. Its line says how many it switches and that it **skips Starter Templates**, and how many are blocked.
**On** turns on, for every session with each command's override cleared, every such mod that is not already fully on;
**Off** turns off the same way every one that is on anywhere. It skips the starter templates and every blocked mod,
saves one mod after another so the writes to `splice.toml` never race, and reads **All on**, **All off** or **N of M
on** at rest. If some saves are refused, it lists each mod with its reason. Neither choice is marked while some mods
are on and others off.

### Suggested tasks and chapters

The `ccd_session` mode ships on for door and head sessions (not Claude Desktop's own sessions). The model can queue an
out-of-scope follow-up, withdraw it, and mark chapter boundaries (`spawn_task`, `dismiss_task`, `mark_chapter`).
Sessions shows them in the open session's right rail:

- **Suggested tasks**: a card per pending task with its title and summary and two buttons. **Do it here** sends the
  task's prompt to this session. **Dismiss** removes it. A card whose press was cut off (the page closed before splice
  answered) is offered again after a minute.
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
To give a provider a system prompt of its own inside one project, see
[Standing system prompts](configuration-reference.md#standing-system-prompts).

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
on Activity with no session and no project, which the answer's **Request** link opens. A model reads **Can't send** when
its provider is not signed in, uses only Claude Code's own sign-in, or runs only in Claude Desktop.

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
finishes; usage can still arrive in each turn's rate-limit headers. `splice usage --json` prints providers, logins and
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

1. The [rate card](configuration-reference.md#providers-models-and-prices) you declared for the model or the command in
   `splice.toml`.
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
legacy commands and their readiness), and `POST /api/manager/start` (finds, adopts, resumes or starts it, never
a second one). Its session, route, gateway model and your yes are kept in
`manager.json` in the state directory.

Where the composer sends a message to the manager: on Sessions with nothing open and no `@`, and on Accounts always.
If the manager is not running, the composer resumes its saved choice. A fresh manager uses the configured
gateway starting model, or an offered legacy command when no gateway default is set. To select a model for
a start, post `{"head":"door","model":"<selector>"}` (the terminal model's `selector` from `GET /api/gateway`) to
`/api/manager/start` with the management key. A start that fails says
**The manager did not start: <reason>**. If the saved model is no longer available, the composer keeps the
draft and offers **Send with…** choices above it. **Keep editing** returns to the draft without sending.
The Up and Down arrows move between choices, Home and End jump to the first and last, and Escape closes
the menu. A startup question (HTTP 202) is answered separately: the message is not sent as an answer to
a permission or a trust prompt.

### The composer's controls

The composer sits at the foot of Sessions and Accounts. It is always open.

| Control | What it does |
| --- | --- |
| Text box | `Enter` sends, `Shift+Enter` is a new line, `Ctrl+K` or `Cmd+K` focuses it from anywhere on the page |
| `@` | Lists accounts on Accounts, or teams and sessions on Sessions; choosing one inserts its name |
| `/` | Lists the page's commands: **/use**, **/move**, **/signin**, **/rename**, **/order**, **/limits** on Accounts, and **/stop**, **/end**, **/continue**, **/switch**, **/rename**, **/team**, **/help** on Sessions (only Sessions' commands act; Accounts' are words for the manager) |
| Line under the box | Where the message goes (**To the manager**, or **To <session> · <model> · <login>**), and the result of a send for a moment (**Sent**, **Sent to 1 of 2 sessions. Not sent to <name>: <why>**, **Not sent: <why>**, **Stopped**) |
| Send / Stop | The round button sends; while a send is in flight it becomes **Stop**. A message nobody took comes back to the box |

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
- [door-and-launchers.md](door-and-launchers.md): the door the Gateway page configures, and how its model list is built.
- [modes-and-extensions.md](modes-and-extensions.md): the modes Settings lists as Splice Mods, including `ccd_session`.
- [mcp-hub-and-sync.md](mcp-hub-and-sync.md): the MCP servers list on Settings.
- [claude-desktop.md](claude-desktop.md): Claude Code Desktop Policy and Desktop harnesses on Settings.
- [peers-and-harnesses.md](peers-and-harnesses.md): sessions that message each other.
- [team-server-mode.md](team-server-mode.md): the server page, per-person keys and budgets.
- [interpretability-and-observability.md](interpretability-and-observability.md): Activity's request record, performance figures and plan usage.
- [disk-and-privacy.md](disk-and-privacy.md): `budgets.json`, `account-pins.json` and the other state files.
- [architecture-and-troubleshooting.md](architecture-and-troubleshooting.md): `splice doctor` and logs.
