# Reach a Cowork chat on Linux

Run from the same graphical login as Claude (Splice). Install Bun, GJS with
AT-SPI and GioUnix, and flock. Agent mail (`wake`) also uses ss, awk, a systemd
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
For agent mail, send **once** through Splice peers. The daemon runs
`splice-cowork wake <peer> --id=<original-send-id> --managed` if the chat needs
waking. Do not follow a peer send with a manual wake. The helper verifies the
Project inbox entry and includes its sender and ID. In managed mode the daemon
returns the final receipt before advancing the inbox cursor. Check the original
ID with `splice peer status` for the waiting reason or final result.

## Phone replies and options

Signed `bridge` and `act` requests never switch windows, open links, borrow a
keyboard or clipboard, or replace a draft. This includes `--now`. An idle seat
is not proof of where the next key will go.

* For ordinary signed words in a running turn, `bridge` first uses Splice's
  loopback `POST /api/desktop/steer` with the original signature and ID. It
  needs the local management key in Splice's state directory
  (`SPLICE_STATE_DIR` for a custom directory) and the control port
  (`SPLICE_CONTROL_PORT`, default 3096). A prompt awaiting an answer holds
  ordinary words. Neither a handoff nor the service's `entered` state is a
  Desktop delivery receipt. An uncertain handoff waits for the original chat
  audit instead of trying a second route.
* For presses, the requested document must already be showing in Desktop. It
  can be behind another application. The command uses the matching accessibility
  button, not a keystroke. If the chat or thread isn't open, the command waits
  for it rather than bringing Desktop forward.
* An answer tied to a card or question has a different signature and cannot
  become an ordinary prompt. For these answers, or when no service took a
  reply, the only window route is direct AT-SPI text insertion into an empty,
  unfocused reply box, followed by Send after the text is checked. Desktop
  builds without EditableText cannot take text this way. Ordinary replies can
  then go through the service on a later running turn. For a tied answer on
  such a build, answer in Desktop or choose an offered option; once the request
  closes the queued action reports `gone`.
* If the box changes after insertion (including Enter), the command never
  clears it or inserts the answer again. It waits for evidence in the chat log.

Read newline-delimited JSON on stdout. While something holds a request back, as
a question in the chat, a draft with a file, a dialog in front of a press or, for
a wake, somebody at the computer, the running command keeps it and reports
`waiting` with a reason. Leave it running to send when clear. Keep the signed
payload on the bridge until confirmed. A `submitted` message has appeared in
the original chat audit; `delivered` requires the matching turn-start event.
If the turn already started when the message appeared, only `delivered` is emitted.
Neither means the agent answered. Repeat the same ID and input to recover a receipt.
Receipts under the profile's splice-wake directory store a digest, audit offset
and message UUID, not reply text. If a send is unconfirmed, inspect the chat
and any unsent draft before using a new ID.

## Agent mail only

A `wake` may open the chat, record a user turn and incur model usage. When
Desktop is in front or the foreground is unknown (including GNOME Wayland),
it waits for one minute without seat activity. On X11 with another application
visibly active it waits five seconds. It leaves existing drafts alone and uses
Desktop's Back action if it switched chats. A prompt holds mail until answered.

A wake pastes long messages in pieces because Desktop can turn a longer paste
into an attachment. While words are in the box unsent, `<receipt>.typing`
stands beside the receipts. On GNOME the clipboard comes back in every format
unless you copied something meanwhile. X11 puts back plain text only: save rich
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
answers. Anything that hands Desktop a link should run this script (feature
`link`) with the same gate, `eli-desktop-link-<uid>` in the temporary folder.

## GNOME Wayland: the Keyboard lender (agent mail only)

Neither phone command uses the extension, RemoteDesktop or key-hold.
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
once when a background route is available. It does not override the matching
chat, prompt, dialog, focus or draft checks. `phone-background` in
`splice-cowork features` identifies this behavior.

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
