package dev.concord.auth.token;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dev.concord.auth.user.User;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * Creates access tokens. Claims are kept minimal: {@code sub} (the user id = customer id), {@code role}, {@code iss},
 * {@code iat}, {@code exp}, {@code jti}. No email or name: a JWT is only signed, not encrypted, so anyone holding it
 * can read every claim.
 */
@Component
public class TokenIssuer {

    public record Token(String value, long expiresInSeconds) {
    }

    private final SigningKey key;
    private final JwtProperties properties;

    public TokenIssuer(SigningKey key, JwtProperties properties) {
        this.key = key;
        this.properties = properties;
    }

    public Token issue(User user) {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(properties.issuer())
                .subject(user.getId())
                .claim("role", user.getRole().name())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(properties.ttl())))
                .jwtID(UUID.randomUUID().toString())
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(key.privateKey().getKeyID()).type(JOSEObjectType.JWT).build(), claims);
        try {
            jwt.sign(new RSASSASigner(key.privateKey()));
        } catch (JOSEException e) {
            throw new IllegalStateException("could not sign token", e);
        }
        return new Token(jwt.serialize(), properties.ttl().toSeconds());
    }
}
