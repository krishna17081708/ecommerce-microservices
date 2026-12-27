package dev.concord.auth;

import dev.concord.auth.token.JwtProperties;
import dev.concord.auth.token.SigningKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** A configured key file survives restarts (same key id); without one, each start makes a new key. */
class SigningKeyTest {

    @Test
    void keyFromPemFile_isTheSameKeyEveryTime(@TempDir Path dir) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        byte[] pkcs8 = generator.generateKeyPair().getPrivate().getEncoded();
        Path pem = dir.resolve("jwt.pem");
        Files.writeString(pem, "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(pkcs8) + "\n-----END PRIVATE KEY-----\n");
        JwtProperties props = new JwtProperties("concord-auth", Duration.ofMinutes(15), pem.toString());

        SigningKey first = new SigningKey(props);
        SigningKey second = new SigningKey(props);

        assertThat(first.privateKey().getKeyID()).isEqualTo(second.privateKey().getKeyID());
        assertThat(first.publicKey().isPrivate()).isFalse();
    }

    @Test
    void withoutAFile_eachStartGeneratesANewKey() throws Exception {
        JwtProperties props = new JwtProperties("concord-auth", Duration.ofMinutes(15), "");
        assertThat(new SigningKey(props).privateKey().getKeyID())
                .isNotEqualTo(new SigningKey(props).privateKey().getKeyID());
    }
}
