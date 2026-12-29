// What the Accounts page's tests share: a made-up Claude login as /api/accounts lists it.
const HOUR = 3_600_000, sec = (ms: number) => Math.floor(ms / 1000);

/** Makes logins whose limits and last read are counted from [now], the clock the test's page is held at; [over] is any
 *  field. */
export const loginsAt = (now: number) => (label: string, name: string, email: string, over: Record<string, unknown> = {}) => ({
  provider: "anthropic", heads: ["claude"], account_labels: { claude: label }, kind: "client", label, selector_key: label,
  display_name: name, email, ref: null, credential_present: true, identity_verified: true, can_rename: true, can_remove: true,
  edit_target: { kind: "pool", id: label }, plan: "max", available: true, selected: false,
  five_hour_used_percent: 20, five_hour_reset_epoch_seconds: sec(now + 2 * HOUR), five_hour_window_seconds: 18_000,
  seven_day_used_percent: 40, seven_day_reset_epoch_seconds: sec(now + 50 * HOUR), seven_day_window_seconds: 604_800,
  observed_at_epoch_seconds: sec(now), ...over,
});
