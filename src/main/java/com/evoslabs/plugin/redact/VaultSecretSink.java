package com.evoslabs.plugin.redact;

import com.evoslabs.plugin.enforce.SecretSink;

/** Stores secret.set values in the encrypted vault and returns a placeholder. */
public final class VaultSecretSink implements SecretSink {
    private final Vault vault;

    public VaultSecretSink(Vault vault) {
        this.vault = vault;
    }

    @Override
    public String store(String key, String value) {
        String path = "secret:" + key;
        String placeholder = Placeholders.generate();
        vault.store(path, placeholder, value);
        return placeholder;
    }
}
