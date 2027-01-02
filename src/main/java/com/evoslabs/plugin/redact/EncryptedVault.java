package com.evoslabs.plugin.redact;

import com.evoslabs.plugin.util.AtomicFiles;
import com.evoslabs.plugin.util.Json;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * AES-256-GCM encrypted on-server vault with a plugin-only restore map.
 *
 * <p>The key lives in plugins/EvosLabs/secret-vault.key with owner-only
 * permissions where supported. Replacements bind the file path and
 * placeholder as AEAD associated data, so a placeholder moved to another
 * file cannot be restored there. Ciphertext never contains the plaintext or
 * an unencrypted hash of it.</p>
 */
public final class EncryptedVault implements Vault {
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final Path keyFile;
    private final Path dataFile;
    private final SecureRandom random = new SecureRandom();
    private byte[] key;
    private VaultData data;

    public EncryptedVault(Path dataFolder) throws IOException {
        Files.createDirectories(dataFolder);
        this.keyFile = dataFolder.resolve("secret-vault.key");
        this.dataFile = dataFolder.resolve("secret-vault.dat");
        this.key = loadOrCreateKey();
        this.data = loadData();
    }

    public Path keyFile() {
        return keyFile;
    }

    public Path dataFile() {
        return dataFile;
    }

    @Override
    public synchronized void store(String path, String placeholder, String plaintext) {
        if (path == null || placeholder == null || plaintext == null) {
            throw new IllegalArgumentException("path, placeholder and plaintext are required");
        }
        List<Entry> entries = data.entries.computeIfAbsent(path, ignored -> new ArrayList<>());
        entries.removeIf(entry -> placeholder.equals(entry.placeholder));
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(associatedData(path, placeholder));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            Entry entry = new Entry();
            entry.placeholder = placeholder;
            entry.nonce = Base64.getEncoder().encodeToString(nonce);
            entry.ciphertext = Base64.getEncoder().encodeToString(ciphertext);
            entries.add(entry);
            persist();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("could not encrypt secret", exception);
        }
    }

    @Override
    public synchronized String restore(String path, String placeholder) {
        if (path == null || placeholder == null) return null;
        List<Entry> entries = data.entries.get(path);
        if (entries == null) return null;
        for (Entry entry : entries) {
            if (!placeholder.equals(entry.placeholder)) continue;
            try {
                byte[] nonce = Base64.getDecoder().decode(entry.nonce);
                byte[] ciphertext = Base64.getDecoder().decode(entry.ciphertext);
                Cipher cipher = Cipher.getInstance(TRANSFORMATION);
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
                cipher.updateAAD(associatedData(path, placeholder));
                return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
            } catch (GeneralSecurityException | IllegalArgumentException exception) {
                return null;
            }
        }
        return null;
    }

    @Override
    public synchronized String ownerOf(String placeholder) {
        if (placeholder == null) return null;
        for (Map.Entry<String, List<Entry>> entry : data.entries.entrySet()) {
            for (Entry stored : entry.getValue()) {
                if (placeholder.equals(stored.placeholder)) return entry.getKey();
            }
        }
        return null;
    }

    @Override
    public synchronized void recordExpected(String path, List<String> placeholders) {
        if (path == null) return;
        data.expected.put(path, placeholders == null ? new ArrayList<>() : new ArrayList<>(placeholders));
        persist();
    }

    @Override
    public synchronized List<String> expected(String path) {
        List<String> values = data.expected.get(path);
        return values == null ? new ArrayList<>() : new ArrayList<>(values);
    }

    private static byte[] associatedData(String path, String placeholder) {
        return (path + "\n" + placeholder).getBytes(StandardCharsets.UTF_8);
    }

    private byte[] loadOrCreateKey() throws IOException {
        if (Files.isRegularFile(keyFile)) {
            byte[] existing = Files.readAllBytes(keyFile);
            if (existing.length != KEY_BYTES) {
                throw new IOException("vault key has an unexpected length");
            }
            return existing;
        }
        byte[] generated = new byte[KEY_BYTES];
        random.nextBytes(generated);
        Files.write(keyFile, generated);
        restrictOwnerOnly(keyFile);
        return generated;
    }

    private VaultData loadData() throws IOException {
        if (!Files.isRegularFile(dataFile)) return new VaultData();
        try {
            VaultData loaded = Json.gson().fromJson(Files.readString(dataFile), VaultData.class);
            if (loaded == null) loaded = new VaultData();
            if (loaded.entries == null) loaded.entries = new LinkedHashMap<>();
            if (loaded.expected == null) loaded.expected = new LinkedHashMap<>();
            return loaded;
        } catch (RuntimeException exception) {
            throw new IOException("secret vault is corrupt", exception);
        }
    }

    private void persist() {
        try {
            AtomicFiles.writeString(dataFile, Json.gson().toJson(data));
            restrictOwnerOnly(dataFile);
        } catch (IOException exception) {
            throw new IllegalStateException("could not persist secret vault", exception);
        }
    }

    private static void restrictOwnerOnly(Path file) {
        try {
            Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
            Files.setPosixFilePermissions(file, ownerOnly);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem: keep the best effort default.
        }
    }

    private static final class VaultData {
        Map<String, List<String>> expected = new LinkedHashMap<>();
        Map<String, List<Entry>> entries = new LinkedHashMap<>();
    }

    private static final class Entry {
        String placeholder;
        String nonce;
        String ciphertext;
    }
}
