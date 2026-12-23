package com.cbpoc.platform.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;

/** Signs real RS256 tokens, so tests go through the production JwtDecoder (signature, exp, aud) without Keycloak. */
public final class TestJwts {

    private static final KeyPair KEYS = generate();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();

    private TestJwts() {
    }

    private static KeyPair generate() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Value for spring.security.oauth2.resourceserver.jwt.public-key-location (issuer-uri must then be empty). */
    public static String publicKeyLocation() {
        try {
            Path pem = Files.createTempFile("test-jwt", ".pub");
            pem.toFile().deleteOnExit();
            Files.writeString(pem, "-----BEGIN PUBLIC KEY-----\n"
                    + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(KEYS.getPublic().getEncoded())
                    + "\n-----END PUBLIC KEY-----\n");
            return pem.toUri().toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String token(String subject, String client, String audience, String scope) {
        return token(subject, client, audience, scope, Instant.now().plusSeconds(300));
    }

    public static String token(String subject, String client, String audience, String scope, Instant expiresAt) {
        String header = encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        String payload = encode("""
                {"sub":"%s","azp":"%s","aud":"%s","scope":"%s","iat":%d,"exp":%d}
                """.formatted(subject, client, audience, scope, expiresAt.getEpochSecond() - 600,
                expiresAt.getEpochSecond()));
        try {
            var signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(KEYS.getPrivate());
            signature.update((header + "." + payload).getBytes(StandardCharsets.US_ASCII));
            return header + "." + payload + "." + URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String encode(String json) {
        return URL.encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }
}
