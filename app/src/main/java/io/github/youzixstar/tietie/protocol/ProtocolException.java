package io.github.youzixstar.tietie.protocol;

import java.io.IOException;

/**
 * A protocol-level failure, either reported by the peer as a status word or
 * detected locally while verifying the peer's payload.
 */
public class ProtocolException extends IOException {

    private static final long serialVersionUID = 1L;

    private final int sw;

    public ProtocolException(int sw, String message) {
        super(message);
        this.sw = sw;
    }

    public ProtocolException(int sw, String message, Throwable cause) {
        super(message, cause);
        this.sw = sw;
    }

    /** The status word that caused the failure, or a local error code. */
    public int getSw() {
        return sw;
    }
}
