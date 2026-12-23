package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.RuntimeMetadataProjection;
import com.aoo.bcg.gamespi.RuntimeMetadataManifestAttestor;
import com.aoo.bcg.gamespi.RuntimeMetadataProjectionSource;
import com.aoo.bcg.common.config.RuntimeConfigKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Reads the release/build-provided manifest resource. This class deliberately
 * has no filesystem path or environment-variable fallback: a production
 * checkout is not a runtime input.
 */
public final class CanonicalRuntimeMetadataManifestReader {
    public static final String DEFAULT_RESOURCE = "/runtime-metadata-canonical-manifest.json";
    public static final String LOCAL_MIRROR_RESOURCE = "/runtime-metadata-local-mirror-manifest.json";
    public static final String MODE_PROPERTY = RuntimeConfigKey.RUNTIME_METADATA_MODE.canonicalName();
    public static final String LOCAL_MIRROR_SHA256 = RuntimeMetadataManifestAttestor.LOCAL_MIRROR_SHA256;
    private static final String SIGNED_STATUS = "SIGNED_CANONICAL_INPUT";
    private static final ObjectMapper JSON = new ObjectMapper();

    private CanonicalRuntimeMetadataManifestReader() { }

    public static RuntimeMetadataProjectionSource bundled() {
        String mode = System.getProperty(MODE_PROPERTY, "production").trim();
        return switch (mode) {
            case "", "production" -> () -> readResource(
                    CanonicalRuntimeMetadataManifestReader.class, DEFAULT_RESOURCE);
            case "local-mirror" -> () -> readLocalMirrorResource(
                    CanonicalRuntimeMetadataManifestReader.class, LOCAL_MIRROR_RESOURCE);
            default -> throw new IllegalStateException("RUNTIME_METADATA_MODE_INVALID mode=" + mode);
        };
    }

    public static RuntimeMetadataProjection readResource(Class<?> anchor, String resourceName) {
        Objects.requireNonNull(anchor, "anchor");
        if (resourceName == null || resourceName.isBlank() || !resourceName.startsWith("/")) {
            throw new IllegalArgumentException("RUNTIME_METADATA_RESOURCE_NAME_INVALID");
        }
        try (InputStream input = anchor.getResourceAsStream(resourceName)) {
            if (input == null) throw new IllegalStateException("RUNTIME_METADATA_RESOURCE_MISSING " + resourceName);
            byte[] bytes = input.readAllBytes();
            Decoded decoded = decode(bytes, SIGNED_STATUS, false);
            return RuntimeMetadataManifestAttestor.attestSignedClasspath(
                    bytes, anchor, resourceName, decoded.edition(), decoded.rows());
        } catch (IOException error) {
            throw new IllegalStateException("RUNTIME_METADATA_RESOURCE_READ_FAILED", error);
        }
    }

    public static RuntimeMetadataProjection read(InputStream input) {
        Objects.requireNonNull(input, "input");
        try {
            return read(input.readAllBytes());
        } catch (IOException error) {
            throw new IllegalStateException("RUNTIME_METADATA_MANIFEST_READ_FAILED", error);
        }
    }

    public static RuntimeMetadataProjection read(byte[] bytes) {
        Decoded decoded = decode(bytes, SIGNED_STATUS, false);
        return new RuntimeMetadataProjection(RuntimeMetadataManifestAttestor.sha256(bytes),
                decoded.edition(), decoded.rows());
    }

    public static RuntimeMetadataProjection readLocalMirror(InputStream input) {
        Objects.requireNonNull(input, "input");
        try {
            return readLocalMirror(input.readAllBytes());
        } catch (IOException error) {
            throw new IllegalStateException("RUNTIME_METADATA_MANIFEST_READ_FAILED", error);
        }
    }

    public static RuntimeMetadataProjection readLocalMirror(byte[] bytes) {
        Decoded decoded = decode(bytes, "LOCAL_MIRROR_INPUT", true);
        return RuntimeMetadataManifestAttestor.attestLocalMirror(bytes, decoded.edition(), decoded.rows());
    }

    private static RuntimeMetadataProjection readLocalMirrorResource(Class<?> anchor, String resourceName) {
        Objects.requireNonNull(anchor, "anchor");
        try (InputStream input = anchor.getResourceAsStream(resourceName)) {
            if (input == null) throw new IllegalStateException("RUNTIME_METADATA_RESOURCE_MISSING " + resourceName);
            return readLocalMirror(input.readAllBytes());
        } catch (IOException error) {
            throw new IllegalStateException("RUNTIME_METADATA_RESOURCE_READ_FAILED", error);
        }
    }

    private static Decoded decode(byte[] bytes, String expectedStatus, boolean localMirror) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length == 0) throw new IllegalStateException("RUNTIME_METADATA_MANIFEST_EMPTY");
        try {
            JsonNode root = JSON.readTree(bytes);
            if (!root.path("schemaVersion").canConvertToInt() || root.path("schemaVersion").asInt() != 1)
                throw new IllegalStateException("RUNTIME_METADATA_MANIFEST_SCHEMA_INVALID");
            requireText(root, "manifestKind", "runtime-metadata-canonical");
            requireText(root, "manifestStatus", expectedStatus);
            if (localMirror && !root.path("localMirrorOnly").asBoolean(false))
                throw new IllegalStateException("RUNTIME_METADATA_LOCAL_MIRROR_MARKER_REQUIRED");
            if (!root.path("consumable").asBoolean(false))
                throw new IllegalStateException("RUNTIME_METADATA_MANIFEST_NOT_CONSUMABLE");
            String edition = requiredText(root, "releaseEdition");
            JsonNode required = root.path("requiredFields");
            if (!required.isArray() || required.size() != RuntimeMetadataProjection.REQUIRED_FIELDS.size())
                throw new IllegalStateException("RUNTIME_METADATA_REQUIRED_FIELDS_INVALID");
            for (int i = 0; i < RuntimeMetadataProjection.REQUIRED_FIELDS.size(); i++)
                if (!RuntimeMetadataProjection.REQUIRED_FIELDS.get(i).equals(required.get(i).asText()))
                    throw new IllegalStateException("RUNTIME_METADATA_REQUIRED_FIELDS_INVALID");
            JsonNode rows = root.path("rows");
            if (!rows.isArray()) throw new IllegalStateException("RUNTIME_METADATA_ROWS_REQUIRED");
            if (rows.size() != RuntimeMetadataProjection.REQUIRED_ROW_COUNT)
                throw new IllegalStateException("RUNTIME_METADATA_ROW_COUNT_INVALID rows=" + rows.size()
                        + " expected=" + RuntimeMetadataProjection.REQUIRED_ROW_COUNT);
            List<RuntimeMetadataProjection.Entry> entries = new ArrayList<>();
            for (JsonNode row : rows) entries.add(parseRow(row));
            return new Decoded(edition, List.copyOf(entries));
        } catch (IOException | RuntimeException error) {
            if (error instanceof IllegalStateException state) throw state;
            throw new IllegalStateException("RUNTIME_METADATA_MANIFEST_INVALID", error);
        }
    }

    private static RuntimeMetadataProjection.Entry parseRow(JsonNode row) {
        if (row == null || !row.isObject()) throw new IllegalStateException("RUNTIME_METADATA_ROW_INVALID");
        return new RuntimeMetadataProjection.Row(requiredInt(row, "gameId"), requiredText(row, "gameCode"),
                requiredText(row, "family"), requiredText(row, "playVersion"), requiredText(row, "regionCode"),
                requiredText(row, "snapshotSchemaVersion"), requiredText(row, "cardCodecVersion"),
                requiredText(row, "eventInterpreterVersion"), requiredText(row, "protocolVersion"),
                requiredText(row, "contractVersion"), requiredText(row, "sourceHash"),
                requiredLong(row, "releaseId"), requiredLong(row, "indexGeneration"));
    }

    private static void requireText(JsonNode node, String name, String expected) {
        if (!node.path(name).isTextual() || !expected.equals(node.path(name).textValue()))
            throw new IllegalStateException("RUNTIME_METADATA_MANIFEST_" + name.toUpperCase() + "_INVALID");
    }
    private static String requiredText(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.isTextual() || value.textValue().isBlank())
            throw new IllegalStateException("RUNTIME_METADATA_FIELD_REQUIRED field=" + name);
        return value.textValue();
    }
    private static int requiredInt(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.canConvertToInt() || value.asInt() <= 0)
            throw new IllegalStateException("RUNTIME_METADATA_FIELD_INVALID field=" + name);
        return value.asInt();
    }
    private static long requiredLong(JsonNode node, String name) {
        JsonNode value = node.path(name);
        if (!value.canConvertToLong() || value.asLong() <= 0)
            throw new IllegalStateException("RUNTIME_METADATA_FIELD_INVALID field=" + name);
        return value.asLong();
    }

    private record Decoded(String edition, List<RuntimeMetadataProjection.Entry> rows) { }

}
