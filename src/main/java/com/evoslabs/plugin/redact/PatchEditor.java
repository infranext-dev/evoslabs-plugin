package com.evoslabs.plugin.redact;

import java.util.List;

/**
 * Patch-preferred edit path. Search/replace patches are applied to the
 * redacted baseline first; a full replacement is used only when no patch is
 * supplied. Every result still passes {@link WriteValidator}.
 */
public final class PatchEditor {
    private final WriteValidator validator;

    public PatchEditor(Vault vault) {
        this.validator = new WriteValidator(vault);
    }

    public record Patch(String oldText, String newText) {
    }

    /** Applies each patch to the redacted baseline, then validates the result. */
    public WriteValidator.Result applyPatches(String path, String baseRedacted, List<Patch> patches) {
        if (path == null || baseRedacted == null) {
            return WriteValidator.Result.reject("INVALID_PATCH", "path and baseline are required");
        }
        if (patches == null || patches.isEmpty()) {
            return WriteValidator.Result.reject("INVALID_PATCH", "at least one patch is required");
        }
        String current = baseRedacted;
        for (Patch patch : patches) {
            if (patch == null || patch.oldText() == null || patch.oldText().isEmpty() || patch.newText() == null) {
                return WriteValidator.Result.reject("INVALID_PATCH", "patch old and new text are required");
            }
            int first = current.indexOf(patch.oldText());
            if (first < 0) {
                return WriteValidator.Result.reject("PATCH_CONFLICT", "patch anchor was not found");
            }
            if (current.indexOf(patch.oldText(), first + 1) >= 0) {
                return WriteValidator.Result.reject("PATCH_CONFLICT", "patch anchor is ambiguous");
            }
            current = current.substring(0, first) + patch.newText() + current.substring(first + patch.oldText().length());
        }
        return validator.validate(path, current);
    }

    /** Prefers patches when present; otherwise validates the full replacement. */
    public WriteValidator.Result writeWithPreferredPatch(
            String path,
            String baseRedacted,
            String fullReplacement,
            List<Patch> patches
    ) {
        if (patches != null && !patches.isEmpty()) {
            return applyPatches(path, baseRedacted, patches);
        }
        return validator.validate(path, fullReplacement);
    }
}
