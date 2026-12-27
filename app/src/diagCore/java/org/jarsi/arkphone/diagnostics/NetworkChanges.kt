package org.jarsi.arkphone.diagnostics

/** Only capabilities present in the log participate in change detection. */
internal data class NetworkFields(
    val wifi: Boolean,
    val cellular: Boolean,
    val ethernet: Boolean,
    val vpn: Boolean,
    val validated: Boolean,
)

/** Confined to the serialized default network callback. */
internal class NetworkChanges<N> {
    private val last = mutableMapOf<N, NetworkFields>()

    fun changed(network: N, fields: NetworkFields) = last.put(network, fields) != fields

    fun lost(network: N) {
        last.remove(network)
    }
}
