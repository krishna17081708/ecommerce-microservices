package dev.concord.events;

/**
 * Auth → Payment: a customer account was created. Payment opens a wallet for it (since M8.5), so a new sign-up can
 * pay for its first order. Carries only the user id (= customer id, the token's {@code sub}); no email or password
 * leaves Auth.
 */
public record UserRegistered(String userId) {
}
