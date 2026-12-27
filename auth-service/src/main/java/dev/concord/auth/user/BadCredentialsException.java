package dev.concord.auth.user;

/** One message for "no such email" and "wrong password": the caller must not learn which emails exist. */
public class BadCredentialsException extends RuntimeException {

    public BadCredentialsException() {
        super("Email or password is wrong");
    }
}
