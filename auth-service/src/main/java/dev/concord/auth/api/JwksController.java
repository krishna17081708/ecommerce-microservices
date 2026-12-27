package dev.concord.auth.api;

import com.nimbusds.jose.jwk.JWKSet;
import dev.concord.auth.token.SigningKey;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** The public key(s) as a JSON Web Key Set, the standard format the gateway's JWT decoder reads. Never the private key. */
@RestController
public class JwksController {

    private final SigningKey key;

    public JwksController(SigningKey key) {
        this.key = key;
    }

    @GetMapping("/.well-known/jwks.json")
    public Map<String, Object> jwks() {
        return new JWKSet(key.publicKey()).toJSONObject(true);
    }
}
