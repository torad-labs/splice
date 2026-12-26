# Wake an idle Cowork chat on Linux

Run from the same graphical login as Claude (Splice). Install Bun, GJS with
AT-SPI and GioUnix, flock, and either GNOME Mutter with busctl and wl-clipboard
(Wayland) or xprintidle and xclip (X11).
Use Desktop's English interface. If Desktop does not expose its web content
to accessibility tools, pass `--force-renderer-accessibility` on its next
full launch. The command does not restart a running app.

From the checkout, with both files together:

```bash
ln -s "$PWD/tools/cowork/main.ts" ~/.local/bin/splice-cowork
```

Use the full Desktop local_ ID, CLI session UUID or registered Project dp- peer ID.
For agent mail, send through Splice peers first, then notify the chat:

```bash
splice-cowork wake "$session" --id=mail-42
```

Use the original peer send ID. Wake verifies the sender against the Project's
authenticated inbox and submits a labelled notification naming that peer.
The [Project mod](../../features/desktop/mods/desktoppeers/README.md) must
be serving that chat for it to read mail. No peer text goes into the composer.
Only signed Torad Code replies can submit free text.

Desktop opens and focuses the chat, records a user turn and may incur model usage.
Avoid typing or copying during submission. The command leaves existing drafts
alone, checks the document and exact pasted text before Send, and restores
plain clipboard text unless it changed. Clipboard managers can retain a copy.
Save rich clipboard content first or use `--replace-clipboard` to discard it.

Read newline-delimited JSON on stdout. While Desktop is in use, has an open
dialog or contains a draft, the running command holds the request and reports
`waiting` with a reason. Leave it running to send when clear. Keep the signed
payload on the bridge until confirmed. A `submitted` message has appeared in
the original chat audit; `delivered` requires the matching turn-start event.
If the turn already started when the message appeared, only `delivered` is emitted.
Neither means the agent answered. Repeat the same ID and input to recover a receipt.
Receipts under the profile's splice-wake directory store a digest, audit offset
and message UUID, not reply text. If a send is unconfirmed, inspect the chat
and any unsent draft before using a new ID.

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
