package com.evoslabs.plugin.redact;

import com.evoslabs.plugin.util.Hashing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EncryptedVaultTest {
    @TempDir
    Path temp;

    @Test
    void storesEncryptedOnDiskAndRestoresAfterReopen() throws Exception {
        Path folder = temp.resolve("data");
        EncryptedVault vault = new EncryptedVault(folder);
        String secret = "correct horse battery staple";
        String placeholder = Placeholders.generate();
        vault.store("plugins/Test/config.yml", placeholder, secret);
        vault.recordExpected("plugins/Test/config.yml", List.of(placeholder));

        String raw = Files.readString(vault.dataFile());
        assertFalse(raw.contains(secret));
        assertFalse(raw.contains(Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8))));
        assertFalse(raw.contains(Hashing.sha256(secret)));
        assertTrue(Placeholders.isToken(placeholder));
        assertFalse(placeholder.contains(Hashing.sha256(secret).substring(0, 8)));

        EncryptedVault reopened = new EncryptedVault(folder);
        assertEquals(secret, reopened.restore("plugins/Test/config.yml", placeholder));
        assertEquals("plugins/Test/config.yml", reopened.ownerOf(placeholder));
        assertEquals(List.of(placeholder), reopened.expected("plugins/Test/config.yml"));
        assertEquals(1, reopened.expected("other.yml").size() == 0 ? 1 : 0);
    }

    @Test
    void rejectsCrossFileAndUnknownRestores() throws Exception {
        EncryptedVault vault = new EncryptedVault(temp.resolve("data"));
        String placeholder = Placeholders.generate();
        vault.store("a.yml", placeholder, "secret");
        assertNull(vault.restore("b.yml", placeholder));
        assertNull(vault.restore("a.yml", Placeholders.generate()));
        assertEquals("a.yml", vault.ownerOf(placeholder));
        assertNull(vault.ownerOf(Placeholders.generate()));
    }

    @Test
    void keyAndDataFilesAreOwnerOnlyWhenPosixIsSupported() throws Exception {
        EncryptedVault vault = new EncryptedVault(temp.resolve("data"));
        vault.store("a.yml", Placeholders.generate(), "secret");
        try {
            Set<PosixFilePermission> keyPerms = Files.getPosixFilePermissions(vault.keyFile());
            assertFalse(keyPerms.contains(PosixFilePermission.GROUP_READ));
            assertFalse(keyPerms.contains(PosixFilePermission.OTHERS_READ));
            Set<PosixFilePermission> dataPerms = Files.getPosixFilePermissions(vault.dataFile());
            assertFalse(dataPerms.contains(PosixFilePermission.GROUP_READ));
            assertFalse(dataPerms.contains(PosixFilePermission.OTHERS_READ));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem.
        }
    }

    @Test
    void tamperedCiphertextFailsToRestoreAndCorruptVaultIsRejected() throws Exception {
        Path folder = temp.resolve("data");
        EncryptedVault vault = new EncryptedVault(folder);
        String placeholder = Placeholders.generate();
        vault.store("a.yml", placeholder, "secret-value");
        String raw = Files.readString(vault.dataFile());
        String tampered = raw.replaceFirst("\"ciphertext\":\"[A-Za-z0-9+/=]+\"", "\"ciphertext\":\"AAAA\"");
        assertFalse(tampered.equals(raw));
        Files.writeString(vault.dataFile(), tampered);
        EncryptedVault reopened = new EncryptedVault(folder);
        assertNull(reopened.restore("a.yml", placeholder));

        Files.writeString(vault.dataFile(), "{not json");
        assertThrows(IOException.class, () -> new EncryptedVault(folder));
    }
}
