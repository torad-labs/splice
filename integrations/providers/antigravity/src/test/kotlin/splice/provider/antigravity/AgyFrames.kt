// Shell lines with which a scripted agy says one frame of session `s-1`, for a script that AgyRig.runScript plays.
package splice.provider.antigravity

internal object AgyFrames {
    fun update(update: String): String =
        """echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1","update":$update}}'"""

    fun answer(id: Int, stop: String): String =
        """echo '{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"$stop"}}'"""
}
