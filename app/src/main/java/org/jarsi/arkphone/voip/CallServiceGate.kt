package org.jarsi.arkphone.voip

/** Main-thread handshake between the one live ARK call and its service.
 *  A service Intent is never proof that the call which requested it is still alive. */
internal class CallServiceGate {
    private class Request(val id: String, val microphone: Boolean, val report: (Boolean) -> Unit)
    private var pending: Request? = null
    private var foreground = false
    val needed get() = foreground || pending != null

    fun request(id: String, microphone: Boolean, launch: () -> Unit, report: (Boolean) -> Unit) {
        val request = Request(id, microphone, report)
        pending = request
        try {
            launch()
        } catch (e: RuntimeException) {
            if (pending !== request) throw e
            pending = null
            report(false)
        }
    }

    /** Return false to retire an orphan start, never a newer request. */
    fun deliver(id: String?, microphone: Boolean, promote: () -> Unit): Boolean {
        val request = pending
        if (request != null && request.id == id && request.microphone == microphone) {
            pending = null
            val promoted = try {
                promote()
                foreground = true
                true
            } catch (_: RuntimeException) {
                false
            }
            request.report(promoted)
        }
        return needed
    }

    fun stop() {
        pending = null
        foreground = false
    }
}
