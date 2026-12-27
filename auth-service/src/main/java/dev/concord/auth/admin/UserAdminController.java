package dev.concord.auth.admin;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * M9: the account ids and roles, for the admin service's rule 6 ("every customer account has a wallet"). No e-mail
 * addresses and never a password hash: the report doesn't need them, so they don't leave this service.
 * Internal: not routed by the gateway (D14).
 */
@RestController
public class UserAdminController {

    private final JdbcTemplate jdbc;

    public UserAdminController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record UserRow(String userId, String role, Instant createdAt) {
    }

    @GetMapping("/admin/users")
    public List<UserRow> users() {
        return jdbc.query("SELECT id, role, created_at FROM users ORDER BY created_at", (rs, i) -> new UserRow(
                rs.getString(1), rs.getString(2), rs.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC)));
    }
}
