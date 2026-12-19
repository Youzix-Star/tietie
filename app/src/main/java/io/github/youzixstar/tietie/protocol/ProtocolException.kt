package io.github.youzixstar.tietie.protocol

import java.io.IOException

/**
 * A protocol-level failure, either reported by the peer as a status word or
 * detected locally while verifying the peer's payload.
 */
class ProtocolException @JvmOverloads constructor(
    val sw: Int,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
