package com.microtech.link.security;

/** Typed Security 2 failure used to preserve the repository error domain. */
public final class Security2Exception extends RuntimeException {
    public enum Kind {
        AUTHENTICATION,
        PROTOCOL,
        SESSION,
    }

    private final Kind kind;

    public Security2Exception(final Kind kind, final String message) {
        super(message);
        this.kind = kind;
    }

    public Security2Exception(final Kind kind, final String message, final Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind getKind() {
        return kind;
    }
}
