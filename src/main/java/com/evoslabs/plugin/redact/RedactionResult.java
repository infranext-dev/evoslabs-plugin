package com.evoslabs.plugin.redact;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Result of in-plugin redaction. Carries no plaintext secret values. */
public final class RedactionResult {
    private final String path;
    private final boolean metadataOnly;
    private final String content;
    private final List<String> placeholders;
    private final Map<SecretCategory, Integer> counts;
    private final double secretRatio;
    private final Map<String, Object> metadata;

    RedactionResult(
            String path,
            boolean metadataOnly,
            String content,
            List<String> placeholders,
            Map<SecretCategory, Integer> counts,
            double secretRatio,
            Map<String, Object> metadata
    ) {
        this.path = path;
        this.metadataOnly = metadataOnly;
        this.content = metadataOnly ? null : content;
        this.placeholders = metadataOnly ? List.of() : List.copyOf(placeholders);
        this.counts = Collections.unmodifiableMap(new EnumMap<>(counts));
        this.secretRatio = secretRatio;
        this.metadata = Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    public String path() {
        return path;
    }

    public boolean metadataOnly() {
        return metadataOnly;
    }

    /** Redacted content; empty when the file exceeded the 40% secret threshold. */
    public Optional<String> content() {
        return Optional.ofNullable(content);
    }

    public List<String> placeholders() {
        return placeholders;
    }

    public Map<SecretCategory, Integer> counts() {
        return counts;
    }

    public int secretCount() {
        return placeholders.size();
    }

    public double secretRatio() {
        return secretRatio;
    }

    /** Agents may only see a secret ratio bucket, never exact secret bytes. */
    public Map<String, Object> metadata() {
        return metadata;
    }
}
