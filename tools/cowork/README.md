# Reach a Cowork chat on Linux

Run from the same graphical login as Claude (Splice). Install Bun, GJS with
AT-SPI and GioUnix, and flock. Resting chats also use ss, awk, a systemd
user manager, and either GNOME Mutter with busctl (Wayland) or xprintidle and
xclip (X11).
Use Desktop's English interface. On GNOME, Desktop shows its page to
accessibility tools a few seconds after one first looks. If yours does not, pass
`--force-renderer-accessibility` on its next full launch. The command only
operates on an already running, accessible app.

From the checkout, with its files together:

```bash
ln -s "$PWD/tools/cowork/main.ts" ~/.local/bin/splice-cowork
```

Or take the files from an installed [Project mod](../../features/desktop/mods/desktoppeers/README.md), which carries
them: `unzip ~/.splice/mods/desktoppeers.jar 'cowork/*' -d <private folder>`, then `bun <private folder>/cowork/main.ts`.

Use the full Desktop local_ ID, CLI session UUID or Project dp- peer ID.
Agent mail does not use this command. Send once through Splice peers. Mail
that cannot enter an active chat stays in its inbox for the next turn.
Use `splice peer status` with the original ID to check the receipt.

## Phone replies and options

The chat's command log determines whether it is working, not which window
has focus. The command rechecks this while waiting. A project can have an
open decision card even after its turn has ended.

* For ordinary signed words in a running turn, `bridge` first uses Splice's
  loopback `POST /api/desktop/steer` with the original signature and ID. It
  needs the local management key in Splice's state directory
  (`SPLICE_STATE_DIR` for a custom directory) and the control port
  (`SPLICE_CONTROL_PORT`, default 3096). A prompt awaiting an answer holds
  ordinary words. Neither a handoff nor the service's `entered` state is a
  Desktop delivery receipt. An uncertain handoff waits for the original chat
  audit instead of trying a second route. The gateway receives the exact
  signed text, including whitespace and line endings. Competing owners or
  a service still starting keep the same ID on the signed route. Only a
  matching `missed` or `not_active` receipt allows a window attempt.
  A conflicting payload requires checking the original receipt. After a
  confirmed rejection, restart with the same signed request. The bridge
  resumes that route and looks for audit entries from the new attempt
  onward. Earlier text typed independently cannot confirm it.
* During a running turn, a signed action can use an already visible matching
  control or an empty, unfocused AT-SPI EditableText box without taking the
  keyboard. It can also wait for the turn to end. An answer tied to a card or
  question has a different signature and cannot become an ordinary prompt.
* An explicit `act --now` signed for Stop can open the exact chat to press
  Stop, including while it is working. The current turn must still match
  at the press. This does not submit or withdraw the waiting message.
  Only a definite miss releases it to another route.
* A bridge that already checks the signed handoff can use `bridge --window-only`
  with the `splice-cowork/window/v1` signature for that ID, target and text.
  This skips the second handoff. It keeps the same claim and audit rules.
* At rest, including when the chat's program ended, Desktop can open the
  requested chat itself. For an option it opens the project's card view and
  follows the exact thread link if Desktop landed on the thread list. For own
  words it can borrow the keyboard and clipboard to paste into an empty box,
  even if Desktop automatically focused it. If a draft is open in that chat,
  a signed card reply can use the thread's separate, empty
  reply box. It never pastes into the project's main composer. After a pause
  in typing, Desktop returns to the original chat by its exact link, without
  copying or clearing the draft.
* Desktop can display the last card ID of a thread reply as a title instead.
  The helper checks the text before that reference, then uses the thread's
  Select All and Copy actions to verify both the thread ID and signed card ID
  before Send. The clipboard comparison stays local. The receipt accepts the
  original text or that exact thread-qualified card in the original chat's log.
* The original ID and audit offset are recorded before inserting or pressing.
  If a press or Enter may already have sent the message, the log settles that
  request. If a keyboard loan ends during Paste, the helper gives back the
  keyboard and checks that the box holds exactly the expected text before
  continuing. Retrying the ID does not submit a second copy.

Read newline-delimited JSON on stdout. While something holds a request back, as
a question in the chat, a draft with a file, or a dialog in front of a press,
the running command keeps it and reports
`waiting` with a reason. Leave it running to send when clear. Keep the signed
payload on the bridge until confirmed. A `submitted` message has appeared in
the original chat audit; `delivered` requires the matching turn-start event.
If the turn already started when the message appeared, only `delivered` is emitted.
Neither means the agent answered. Repeat the same ID and input to recover a receipt.
Receipts under the profile's splice-wake directory store a digest, audit offset
and message UUID, not reply text. If a send is unconfirmed, inspect the chat
and any unsent draft before using a new ID.

## Desktop closed: a sleeping Project thread

With `--seat`, `bridge` starts a Project thread itself when Desktop is not running (feature `project-seat`). It needs
`seatd` and `claude-splice` on the PATH. Without the option, or for any other chat, the request waits for Desktop as
before.

* seatd holds one seat for the thread, `project-<chat id>`, so two programs never write one conversation. A second
  message waits for the first one's turn to end and then starts the thread again. A thread whose own program still
  runs outside a seat is not started.
* The program is Claude Code on Splice's launcher, resuming the thread's own session in the chat's own folder and
  Claude folder. It keeps the thread's model, reasoning level, permission mode and connected folders from its record,
  and reads the project's instructions as `spaces.json` has them now. It runs one turn and ends.
* Desktop's own tools are not there: no workspace shell, file cards, other threads or connectors, and nobody to
  approve a tool call. The model is told so, and a call that needs an approval is refused by Claude Code. A thread set
  to skip permissions asks before each call here. Gemini threads are left to Desktop.
* The message goes in with its exact signed words, under an id made from the chat and the request ID. The receipt is
  `delivered` with `"in":"transcript"` once the thread's transcript holds that id: Desktop's log has no row for it.
  Repeat the same ID and input to read it again. A start that took no message fails with the program's last words,
  and the same request may then start the thread again.
* What Desktop's log left open when it closed, a turn or a prompt, holds such a message back no longer.

Desktop shows the turn the next time it opens the thread, from the transcript.

## Pasting at rest

The helper pastes long messages in pieces because Desktop can turn a longer paste
into an attachment. While words are in the box unsent, `<receipt>.typing`
stands beside the receipts. On GNOME the clipboard comes back in every format
unless you copied something meanwhile, which ends the paste and stays. A copy
with a format that can't be read is left alone, and nothing is pasted, unless you
use `--replace-clipboard`. X11 puts back plain text only: save rich
content first or use `--replace-clipboard` to discard it. Clipboard managers
can retain a copy.

## Presses: stop, answer a prompt, answer a decision card

`splice-cowork act <target> --id=<id>` reads `{"act":"…","signature":"…"}`.
`act` is JSON text, signed as `["splice-cowork/act/v1", target, id, act]`:

| `act` | Does | Done when Desktop logs |
| --- | --- | --- |
| `{"kind":"stop","turn"}` | Stops the running turn | that turn's end |
| `{"kind":"permission","request","choice":"once"\|"deny"}` | Allow once, or Decline | that request's response |
| `{"kind":"question","request","answers":[{"question","options","many","chosen"}]}` | Picks options, by position | that request's response |
| `{"kind":"card","card","options","option"}` | Presses an option of a decision card | that card's press |
| `{"kind":"reply","text","card"?,"request"?}` | Sends own words as the answer | the message, or that request's response |

`turn` is the `command_uuid` that started it in `audit.jsonl`, `request` the uuid
of a `permission_request` there, and `card` the card's `cmsg_` id. Each is looked
up in the log first and again right before the press. If that turn, request or
card is over, nothing is pressed and the
result is `gone`. A request behind an earlier one waits for that one's answer,
since Desktop shows the oldest first. The options must be the ones on screen, in order, and a prompt
must have stood still for a moment. It never offers a lasting permission.
`splice-cowork features` lists what this version can do.

## Links to Desktop

Desktop opens a chat by a link, which a second start of the app carries. When the
running Desktop is frozen, that second start ends it after 20 seconds, with every
chat in it. `link.sh LOCK GATE COMMAND...` carries links without that risk: one at
a time, none while another waits untaken, and it ends a carrier that isn't
answered in 10 seconds. The link stays queued and Desktop takes it once it
answers. A link that got no turn within that time is not sent: the script ends
with 75, and `splice-cowork` keeps the request and asks again. Anything that hands Desktop a link should run this script (feature
`link`) with the same gate, `eli-desktop-link-<uid>` in the temporary folder.

## GNOME Wayland: the Keyboard lender

Working phone turns do not use the extension, RemoteDesktop or key-hold.
Desktop's Paste does nothing unless its window has the keyboard, and on Wayland no program can take that. When the
GNOME Shell extension in this folder is loaded, it lends Desktop the keyboard for the paste (about half a second)
without raising or moving anything, and returns it afterwards or at the person's first key.

When the extension is not loaded (for example before a log-out), `splice-cowork` falls back to
`org.gnome.Mutter.RemoteDesktop` (`remote-keyboard.js`) to switch focus to Desktop, verify `ACTIVE` via AT-SPI, paste,
and return focus to the previous window. Around that focus borrow, `key-hold.ts` holds evdev keyboards exclusively
(`EVIOCGRAB`) and can replay keys through `/dev/uinput`. Restoration is best
effort: an Alt+Tab or a matching application PID does not prove the original
window regained focus. If the hold reaches its hard timeout, buffered keys are
discarded, not replayed. Mouse input isn't held. If the screen is locked, it sends no keys and waits until unlocked.

```bash
cp -r "tools/cowork/keyboard-lender@torad.ai" ~/.local/share/gnome-shell/extensions/
```

Log out and in, since GNOME finds a new extension only at login, then run
`gnome-extensions enable keyboard-lender@torad.ai`. It serves `ai.torad.KeyboardLender` on the session bus, which
any program of the same user can call, and it lends the keyboard to a Claude window only, for three seconds at most.

## Send now

`--now` on `bridge` (feature `bridge-now`) or `act` (feature `act-now`) goes in at
once when a route is available. It does not authorize replacing a draft or
answering a different chat or request. `phone-at-rest` in `splice-cowork features`
identifies the split between working and resting delivery.

### Forward a signed priority

Check for `signed-steer` in `splice-cowork features`. In addition to the original
`text` and `signature`, supply the signed `session`, `priority`, `gatewaySignature`
and, for v3, the original `gatewayTurn` on stdin. Use the
[gateway signature format](../../docs/specs/gateway-contracts.md) and the full
local chat ID. Use v3 for a new integration. It identifies the exact turn that
may be interrupted. A v2 signature identifies only the session.

The command forwards one signed operation per invocation, even during a tool
pause. To promote an existing `next`, keep the message ID, text, target and
session. Sign `now` for the turn shown at the press. On a lost response,
retry that exact envelope. `--now` alone carries no gateway authority.
The response reports `delivery` and any `gateway` and `effect` fields.
A handoff or interruption does not prove entry. Read the receipt by ID.
A confirmed miss or inactive route permits a separate signed window request.
The command never turns an uncertain gateway operation into a window paste.

For legacy native sends, a bridge restart resumes a handed attempt by
checking its receipt. A failed status read repeats only the read.
An open question keeps a rejected send pending until the question clears.

## Signed Torad Code replies

Only the signed-in bridge should sign, after authenticating the owner.
Pin its Ed25519 SPKI public PEM in the Desktop profile at
`splice-wake/torad-code.pub`. Keep its private key outside agent reach.
Use `splice-cowork bridge <target> --id=<id>` and pipe JSON
`{"text":"…","signature":"…"}`, signing the UTF-8 bytes of
`JSON.stringify(["splice-cowork/v1", target, id, text])` with standard
base64 output. Use the exact address and ID again for retries.

Only this verified path reports `ownerVerified: true` in the submission
receipt. Associate it with the returned Desktop UUID, not a text prefix.
Desktop itself displays a normal user turn. This trusts the local installation
and pinned key; it cannot protect against a process able to replace either.
