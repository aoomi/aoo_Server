package com.aoo.bcg.gamespi;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Trust boundary for an already decoded runtime-metadata manifest. */
public final class RuntimeMetadataManifestAttestor {
    public static final String PRODUCTION_RESOURCE = "/runtime-metadata-canonical-manifest.json";
    public static final String LOCAL_MIRROR_SHA256 = "31d04c18a734620a7c80320bb517022ca65d243a512c3423b93247e7d56e6199";
    private static final String READER_CLASS = "com.aoo.bcg.bootstrap.CanonicalRuntimeMetadataManifestReader";

    private RuntimeMetadataManifestAttestor() { }

    public static RuntimeMetadataProjection attestSignedClasspath(byte[] bytes, Class<?> anchor,
            String resourceName, String edition, List<RuntimeMetadataProjection.Entry> entries) {
        Objects.requireNonNull(anchor, "anchor");
        if (!READER_CLASS.equals(anchor.getName()) || !PRODUCTION_RESOURCE.equals(resourceName)) {
            throw new IllegalStateException("RUNTIME_METADATA_SIGNED_RESOURCE_AUTHORITY_INVALID");
        }
        try (InputStream embedded = anchor.getResourceAsStream(resourceName)) {
            if (embedded == null || !Arrays.equals(bytes, embedded.readAllBytes())) {
                throw new IllegalStateException("RUNTIME_METADATA_SIGNED_RESOURCE_FINGERPRINT_INVALID");
            }
        } catch (java.io.IOException error) {
            throw new IllegalStateException("RUNTIME_METADATA_SIGNED_RESOURCE_READ_FAILED", error);
        }
        return RuntimeMetadataProjection.trusted(sha256(bytes), edition, entries,
                RuntimeMetadataProjection.Trust.SIGNED_CANONICAL);
    }

    public static RuntimeMetadataProjection attestLocalMirror(byte[] bytes, String edition,
            List<RuntimeMetadataProjection.Entry> entries) {
        requireLocalMirror(bytes);
        return RuntimeMetadataProjection.trusted(sha256(bytes), edition, entries,
                RuntimeMetadataProjection.Trust.VERIFIED_LOCAL_MIRROR);
    }

    /** An untrusted caller cannot gain trust without decoder-owned rows. */
    public static RuntimeMetadataProjection attestLocalMirror(byte[] bytes) {
        requireLocalMirror(bytes);
        throw new IllegalStateException("RUNTIME_METADATA_LOCAL_MIRROR_DECODER_REQUIRED");
    }

    private static void requireLocalMirror(byte[] bytes) {
        if (!"local-mirror".equals(System.getProperty("aoo.runtime.metadata.mode"))) {
            throw new IllegalStateException("RUNTIME_METADATA_LOCAL_MIRROR_MODE_REQUIRED");
        }
        if (!LOCAL_MIRROR_SHA256.equals(sha256(bytes))) {
            throw new IllegalStateException("RUNTIME_METADATA_LOCAL_MIRROR_FINGERPRINT_INVALID");
        }
    }

    public static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
