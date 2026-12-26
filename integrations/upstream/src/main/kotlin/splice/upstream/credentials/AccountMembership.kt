// NEW: split from AccountPool — one immutable account membership snapshot.
package splice.upstream.credentials

internal class AccountMembership(accounts: List<PoolAccount>) {
    val accounts: List<PoolAccount> = accounts.toList().also {
        require(it.count(PoolAccount::primary) == 1) { "account pool must have exactly one primary" }
    }
    val byLabel: Map<String, PoolAccount> = this.accounts.associateBy(PoolAccount::label)
    val primary: PoolAccount = this.accounts.single(PoolAccount::primary)

    init {
        require(this.accounts.isNotEmpty()) { "account pool must not be empty" }
        require(byLabel.size == this.accounts.size) { "account labels must be unique" }
    }
}
