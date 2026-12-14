package com.example.essentialsx;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * CI-only tests for the manual-UUID branch: the Nezha UUID must be filled
 * in by the user, there is no public-IP lookup and no random fallback.
 */
public final class IdentitySmoke {
    private static final String SAMPLE_UUID = "38ee6b9d-8ed7-4593-8fe0-1e362327b8ef";
    private static final String OTHER_UUID = "123e4567-e89b-12d3-a456-426614174000";

    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    private static void reject(String uuid) throws Exception {
        try {
            NezhaIdentity.resolve(uuid);
            throw new AssertionError("Missing or invalid manual UUID was accepted");
        } catch (NezhaIdentity.IdentityException expected) {
            // A missing/bad NEZHA_UUID must not create a random UUID.
        }
    }

    public static void main(String[] args) throws Exception {
        check(SAMPLE_UUID.equals(NezhaIdentity.resolve(SAMPLE_UUID)), "manual UUID not accepted");
        check(OTHER_UUID.equals(NezhaIdentity.resolve(OTHER_UUID.toUpperCase())),
                "manual UUID was not canonicalized");
        check(SAMPLE_UUID.equals(NezhaIdentity.resolve("  " + SAMPLE_UUID + "  ")),
                "manual UUID whitespace was not trimmed");
        reject("");
        reject("   ");
        reject(null);
        reject("not-a-uuid");
        reject("198.51.100.42");

        // RuntimeConfig reads NEZHA_UUID/NZ_UUID only; identity-IP settings
        // from other branches are ignored on this branch.
        check(SAMPLE_UUID.equals(RuntimeConfig.stableUuid(Map.of("NEZHA_UUID", SAMPLE_UUID))),
                "configured NEZHA_UUID was not respected");
        check(OTHER_UUID.equals(RuntimeConfig.stableUuid(Map.of("NZ_UUID", OTHER_UUID))),
                "configured NZ_UUID was not respected");
        try {
            RuntimeConfig.stableUuid(Map.of("NEZHA_IDENTITY_IP", "198.51.100.42"));
            throw new AssertionError("NEZHA_IDENTITY_IP must not produce a UUID on this branch");
        } catch (NezhaIdentity.IdentityException expected) {
            // Expected: no IP-derived identity here.
        }

        // Sing-box node derivation: stable, seed-separated from the probe.
        String node = NezhaIdentity.deriveUuid("singbox-node-uuid:" + SAMPLE_UUID);
        check(node.equals(NezhaIdentity.deriveUuid("singbox-node-uuid:" + SAMPLE_UUID)),
                "derived node UUID is not stable");
        check(!node.equals(SAMPLE_UUID), "derived node UUID collides with the probe UUID");
        check(!node.equals(NezhaIdentity.deriveUuid("singbox-node-uuid:" + OTHER_UUID)),
                "different NEZHA_UUID values derive the same node UUID");

        // Do not read, delete or overwrite the random UUID left by older versions.
        Path oldFile = RuntimePaths.base().resolve(".runtime").resolve("ceshisonz-nezha.uuid");
        Files.createDirectories(oldFile.getParent());
        Files.writeString(oldFile, OTHER_UUID + "\n", StandardCharsets.UTF_8);
        check(SAMPLE_UUID.equals(RuntimeConfig.stableUuid(Map.of("NEZHA_UUID", SAMPLE_UUID))),
                "old random UUID file was used instead of NEZHA_UUID");
        check((OTHER_UUID + "\n").equals(Files.readString(oldFile, StandardCharsets.UTF_8)),
                "old UUID file was changed");

        System.out.println("Manual UUID validation, no-IP/no-random fallback and node derivation passed.");
    }
}
