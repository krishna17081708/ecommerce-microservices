package dev.concord.auth.api;

import dev.concord.auth.token.TokenIssuer;
import dev.concord.auth.user.AccountService;
import dev.concord.auth.user.User;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /auth/signup} and {@code POST /auth/login}. Reached through the gateway as {@code /api/auth/…}, the only
 * routes (with the product catalogue) that need no token.
 */
@RestController
@RequestMapping("/auth")
public class AuthController {

    private final AccountService accounts;
    private final TokenIssuer tokens;

    public AuthController(AccountService accounts, TokenIssuer tokens) {
        this.accounts = accounts;
        this.tokens = tokens;
    }

    /** Passwords: 8–72 characters (72 = what BCrypt reads; a longer one would be silently cut). */
    public record SignUpRequest(@NotBlank @Email @Size(max = 254) String email,
                                @NotBlank @Size(min = 8, max = 72) String password) {
    }

    public record LogInRequest(@NotBlank String email, @NotBlank String password) {
    }

    public record SignUpResponse(String userId, String email) {
    }

    public record TokenResponse(String accessToken, String tokenType, long expiresIn) {
    }

    @PostMapping("/signup")
    @ResponseStatus(HttpStatus.CREATED)
    public SignUpResponse signUp(@Valid @RequestBody SignUpRequest request,
                                 @RequestHeader(value = "X-Correlation-Id", required = false) String correlationId) {
        // The gateway sets a safe id; anything else (a direct call with junk) is dropped rather than logged.
        String safeId = correlationId != null && correlationId.matches("[A-Za-z0-9._-]{1,64}") ? correlationId : null;
        User user = accounts.signUp(request.email(), request.password(), safeId);
        return new SignUpResponse(user.getId(), user.getEmail());
    }

    @PostMapping("/login")
    public TokenResponse logIn(@Valid @RequestBody LogInRequest request) {
        TokenIssuer.Token token = tokens.issue(accounts.logIn(request.email(), request.password()));
        return new TokenResponse(token.value(), "Bearer", token.expiresInSeconds());
    }
}
