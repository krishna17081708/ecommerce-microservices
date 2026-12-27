package dev.concord.auth.user;

/** Put into the token's "role" claim; the gateway forwards it as X-User-Role. ADMIN is used from M9 on. */
public enum Role {
    CUSTOMER,
    ADMIN
}
