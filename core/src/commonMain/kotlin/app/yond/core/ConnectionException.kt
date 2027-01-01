package app.yond.core

/** The connection failed or ended. */
class ConnectionException(val reason: Reason, detail: String? = null, cause: Throwable? = null) :
    Exception(if (detail == null) reason.name else "${reason.name}: $detail", cause) {

    enum class Reason {
        UNREACHABLE,
        /** Something else answers at that address, or the daemon was set up anew. */
        WRONG_CERTIFICATE,
        /** This device was never paired, or no longer is. */
        NOT_PAIRED,
        /** The other side does not speak our protocol. */
        PROTOCOL,
    }
}
