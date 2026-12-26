[Wiki home](README.md) · [Release notes](../../CHANGELOG.md)

# Upgrading from 0.7.3 and back

## Before upgrading

Run `splice check-config` and `splice doctor`. Fix any mistakes they name in `splice.toml`.
Keep a copy of the file if you plan to try new settings and then go back.

If you run a seatd daemon from Splice's copy, back up its database **before** restarting it on seatd 0.3.0.
An older seatd cannot open the new database. See [Moving to seatd 0.3.0](getting-started.md#moving-to-seatd-030).
You can use Splice without seatd. A plain terminal launch then stays in that terminal, and features that
need a persistent seat are unavailable.

## Upgrade

Run `splice upgrade --wait` to let active answers finish before the launcher changes.
Then run `splice setup --update` to see optional changes and `splice doctor` to check
which providers are available. Fully quit and reopen Claude Desktop so it reads the new configuration.

**If 0.7.3 comes back:** the old updater runs this upgrade. It rolls back for any failed health check, even
one that was already failing. Fix the reported issue and retry, or run the [installer](getting-started.md#install-a-release)
once. Run `splice restart` if the installer tells you the old daemon is still running. Check the running version with
`splice status`. A warning about missing seatd alone does not require you to install it.

If MCP tools fail in every session after the upgrade on Linux, restart the old front once with
`systemctl --user restart splice-mcp-front.service`. This interrupts calls the old front was still handling.

## Roll back

Run `splice upgrade --rollback`. If 0.7.3 does not understand settings you added, review the list before agreeing
to set them aside. Splice keeps a backup and comments out those settings. For unattended use, after reviewing
the list, run `splice upgrade --rollback --set-aside`. To keep the new settings for a later upgrade, leave them
commented until you are back on a version that understands them.

Check `splice status` and `splice doctor`. Restart sessions you opened with 0.8.0 to restore their peer tools.
If Claude (Splice) was using another machine's gateway, it returns to this machine's gateway.
Keep a team server's disk: 0.7.3 cannot restore a server backup written by 0.8.0. Rolling Splice back does
not roll seatd's database back.
