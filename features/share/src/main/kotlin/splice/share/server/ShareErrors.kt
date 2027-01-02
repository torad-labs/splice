// What every error a share listener answered with started with. No build opens that listener any more; a machine on an
// older build still answers a `[remote.<command>]` here with it, and the reason is said without it (ShareHttp).
package splice.share.server

internal const val SHARE_ERROR_PREFIX = "splice share: "
