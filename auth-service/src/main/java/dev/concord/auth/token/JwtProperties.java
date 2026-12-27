package dev.concord.auth.token;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * @param issuer         the "iss" claim; the gateway accepts only this issuer
 * @param ttl            token lifetime; short because a JWT can't be revoked before it expires
 * @param privateKeyFile PEM (PKCS#8) RSA private key; blank = generate one at startup
 */
@ConfigurationProperties("concord.auth.jwt")
public record JwtProperties(
        @DefaultValue("concord-auth") String issuer,
        @DefaultValue("15m") Duration ttl,
        @DefaultValue("") String privateKeyFile) {
}
