package dev.concord.auth.user;

import dev.concord.events.EventTypes;
import dev.concord.events.Topics;
import dev.concord.events.UserEventEnvelope;
import dev.concord.events.UserRegistered;
import dev.concord.messaging.outbox.OutboxWriter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * Sign-up and log-in. Passwords are stored as BCrypt hashes (salted, deliberately slow: cost 10 ≈ tens of ms per
 * check, which makes guessing expensive). BCrypt only looks at the first 72 bytes, so longer passwords are refused
 * at the API instead of being silently cut.
 */
@Service
public class AccountService {

    private final UserRepository users;
    private final OutboxWriter outbox;
    private final PasswordEncoder encoder = new BCryptPasswordEncoder();
    /** Checked when the email is unknown, so "no such user" takes as long as "wrong password" (no timing leak). */
    private final String dummyHash = encoder.encode("not-a-real-password-" + UUID.randomUUID());

    public AccountService(UserRepository users, OutboxWriter outbox) {
        this.users = users;
        this.outbox = outbox;
    }

    /**
     * Creates a customer and, in the SAME transaction, an outbox row with {@code UserRegistered} (M8.5): Payment opens
     * a wallet when it sees it. Both commit or neither does, so there is never a user whose event was lost, nor an
     * event for a user that doesn't exist. The wallet appears a moment later (eventual consistency).
     */
    @Transactional
    public User signUp(String email, String password, String correlationId) {
        User user = create(UUID.randomUUID().toString(), email, password, Role.CUSTOMER);
        outbox.append(Topics.AUTH_EVENTS, UserEventEnvelope.of(EventTypes.USER_REGISTERED, user.getId(), correlationId,
                new UserRegistered(user.getId())));
        return user;
    }

    /**
     * For the demo seed: a user with a chosen id (the id of an existing demo wallet). Does nothing if present.
     * Publishes no event: the demo wallets are seeded in Payment's own database.
     */
    @Transactional
    public void ensureUser(String id, String email, String password, Role role) {
        if (!users.existsById(id) && !users.existsByEmail(normalize(email))) {
            create(id, email, password, role);
        }
    }

    @Transactional(readOnly = true)
    public User logIn(String email, String password) {
        User user = users.findByEmail(normalize(email)).orElse(null);
        String hash = user == null ? dummyHash : user.getPasswordHash();
        boolean matches = encoder.matches(password, hash);
        if (user == null || !matches) {
            throw new BadCredentialsException();
        }
        return user;
    }

    private User create(String id, String email, String password, Role role) {
        String normalized = normalize(email);
        if (users.existsByEmail(normalized)) {
            throw new EmailTakenException();
        }
        try {
            return users.saveAndFlush(new User(id, normalized, encoder.encode(password), role, Instant.now()));
        } catch (DataIntegrityViolationException raceLost) {
            // two sign-ups with the same email at the same moment: the unique key lets only one through
            throw new EmailTakenException();
        }
    }

    static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
