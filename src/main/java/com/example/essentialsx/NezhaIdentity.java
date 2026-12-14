package com.example.essentialsx;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/**
 * Manual identity: the Nezha UUID is filled in by the user (NEZHA_UUID in
 * logs/.mcchajian/.env or the process environment). This branch never
 * queries the public IP and never generates a random UUID; a missing or
 * malformed NEZHA_UUID simply keeps the agent off.
 */
final class NezhaIdentity {
    private NezhaIdentity() {}

    /** Validates the user-supplied Nezha UUID; blank or malformed is fatal. */
    static String resolve(String configuredUuid) throws IdentityException {
        if (configuredUuid == null || configuredUuid.isBlank()) {
            throw new IdentityException(
                    "NEZHA_UUID is not set; fill it in logs/.mcchajian/.env "
                            + "(this branch does not query the public IP)");
        }
        return canonicalUuid(configuredUuid.trim(), "NEZHA_UUID");
    }

    /** Canonical lowercase UUID, or IdentityException naming the bad setting. */
    static String canonicalUuid(String value, String setting) throws IdentityException {
        try {
            String canonical = UUID.fromString(value).toString();
            if (!canonical.equalsIgnoreCase(value)) throw new IllegalArgumentException();
            return canonical;
        } catch (IllegalArgumentException error) {
            throw new IdentityException(setting + " is not a valid UUID");
        }
    }

    /** Deterministic v4-shaped UUID from a seed string (SHA-256, first 16 bytes). */
    static String deriveUuid(String seed) throws IOException {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256")
                    .digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException error) {
            throw new IOException("SHA-256 is unavailable", error);
        }
        digest[6] = (byte) ((digest[6] & 0x0f) | 0x40);
        digest[8] = (byte) ((digest[8] & 0x3f) | 0x80);
        ByteBuffer bytes = ByteBuffer.wrap(digest);
        return new UUID(bytes.getLong(), bytes.getLong()).toString();
    }

    static final class IdentityException extends IOException {
        IdentityException(String message) {
            super(message);
        }
    }
}
