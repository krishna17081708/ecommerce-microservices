package dev.concord.auth.token;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

/**
 * The RSA key pair tokens are signed with (decision D10: RS256). Only this service holds the private key; the gateway
 * gets the public half from {@code /.well-known/jwks.json} and can verify tokens but never create one.
 *
 * <p>The key id ({@code kid}) is the key's RFC 7638 thumbprint, so a verifier can tell keys apart during a rotation.
 */
@Component
public class SigningKey {

    private static final Logger log = LoggerFactory.getLogger(SigningKey.class);

    private final RSAKey key;

    public SigningKey(JwtProperties properties) throws IOException, GeneralSecurityException, JOSEException {
        if (properties.privateKeyFile().isBlank()) {
            log.warn("No concord.auth.jwt.private-key-file: generated a new RSA key. Tokens issued before a restart "
                    + "become invalid, and several instances would not accept each other's tokens.");
            RSAKey generated = new RSAKeyGenerator(2048).keyUse(KeyUse.SIGNATURE).generate();
            this.key = new RSAKey.Builder(generated).keyIDFromThumbprint().build();
        } else {
            this.key = load(Path.of(properties.privateKeyFile()));
        }
    }

    public RSAKey privateKey() {
        return key;
    }

    public RSAKey publicKey() {
        return key.toPublicJWK();
    }

    private static RSAKey load(Path file) throws IOException, GeneralSecurityException, JOSEException {
        String base64 = Files.readString(file)
                .replaceAll("-----(BEGIN|END) PRIVATE KEY-----", "").replaceAll("\\s", "");
        KeyFactory rsa = KeyFactory.getInstance("RSA");
        RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) rsa.generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        // an RSA private key in CRT form also carries the public exponent, so the public key can be rebuilt from it
        RSAPublicKey publicKey = (RSAPublicKey) rsa.generatePublic(
                new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
        return new RSAKey.Builder(publicKey).privateKey(privateKey).keyUse(KeyUse.SIGNATURE)
                .keyIDFromThumbprint().build();
    }
}
