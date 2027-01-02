package com.evoslabs.plugin.enforce;

import com.evoslabs.plugin.redact.InMemoryVault;
import com.evoslabs.plugin.redact.VaultSecretSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnforcementGateTest {
    @TempDir
    Path temp;

    private Path serverRoot() throws Exception {
        Path root = temp.resolve("server");
        Files.createDirectories(root.resolve("plugins/TestPlugin"));
        Files.createDirectories(root.resolve("plugins/EvosLabs"));
        return root;
    }

    @Test
    void enforcesScopeJarGatingAndCircuitBreakerTogether() throws Exception {
        Path root = serverRoot();
        AtomicLong clock = new AtomicLong(1_000_000L);
        EnforcementGate gate = EnforcementGate.open(
                root, root.resolve("plugins/EvosLabs"), clock::get, null);

        assertTrue(gate.authorize(new Operation.FileWrite("plugins/TestPlugin/config.yml")).allowed());
        assertEquals("SCOPE_DENIED",
                gate.authorize(new Operation.FileWrite("plugins/EvosLabs/config.yml")).code());
        assertEquals("JAR_WRITE_REQUIRES_DEPLOY",
                gate.authorize(new Operation.FileWrite("plugins/TestPlugin/evil.jar")).code());
        assertEquals("TRAVERSAL",
                gate.authorize(new Operation.FileRead("logs/../server.properties")).code());
        assertEquals("NEVER_ACCESS",
                gate.authorize(new Operation.FileRead("world/level.dat")).code());
        assertTrue(gate.authorize(new Operation.FileRead("logs/latest.log")).allowed());

        for (int i = 0; i < 10; i++) {
            assertTrue(gate.authorize(new Operation.JarWrite(
                    OperationType.JAR_WRITE_MARKETPLACE, "plugins/TestPlugin/p" + i + ".jar")).allowed());
        }
        Decision deniedJar = gate.authorize(new Operation.JarWrite(
                OperationType.JAR_WRITE_DEPLOY, "plugins/TestPlugin/p10.jar"));
        assertFalse(deniedJar.allowed());
        assertEquals("CIRCUIT_BREAKER_OPEN", deniedJar.code());

        for (int i = 0; i < 30; i++) {
            assertTrue(gate.authorize(new Operation.Command("say hi")).allowed());
        }
        assertFalse(gate.authorize(new Operation.Command("say hi")).allowed());

        for (int i = 0; i < 5; i++) {
            assertTrue(gate.authorize(new Operation.Privilege("op Steve")).allowed());
        }
        assertFalse(gate.authorize(new Operation.Privilege("deop Steve")).allowed());

        for (int i = 0; i < 3; i++) {
            assertTrue(gate.authorize(new Operation.Restart()).allowed());
        }
        assertFalse(gate.authorize(new Operation.Restart()).allowed());
        assertEquals(10, gate.breaker().count(CircuitBreaker.Category.JAR));
        assertTrue(Files.isRegularFile(root.resolve("plugins/EvosLabs/enforcement-breaker.json")));
    }

    @Test
    void secretSetIsATypedOperationThatNeverLeaksTheValue() throws Exception {
        Path root = serverRoot();
        InMemoryVault vault = new InMemoryVault();
        EnforcementGate gate = EnforcementGate.open(
                root, root.resolve("plugins/EvosLabs"), System::currentTimeMillis, new VaultSecretSink(vault));

        String plaintext = "super-secret-value-123";
        Decision result = gate.authorize(new Operation.SecretSet("api_key", plaintext));
        assertTrue(result.allowed());
        assertNotNull(result.placeholder());
        assertTrue(result.placeholder().startsWith("__EVOS_SECRET_"));
        assertFalse(result.reason().contains(plaintext));
        assertFalse(result.toString().contains(plaintext));
        assertFalse(new Operation.SecretSet("api_key", plaintext).toString().contains(plaintext));
        assertEquals(plaintext, vault.restore("secret:api_key", result.placeholder()));
        assertEquals(0, gate.breaker().count(CircuitBreaker.Category.COMMAND));

        assertFalse(gate.authorize(new Operation.SecretSet("bad key!", "value")).allowed());
        assertFalse(gate.authorize(new Operation.SecretSet("api_key", "")).allowed());
        assertEquals("INVALID_SECRET_VALUE",
                gate.authorize(new Operation.SecretSet("api_key", "")).code());
        assertNull(gate.authorize(new Operation.SecretSet("api_key", "x".repeat(70_000))).placeholder());
    }

    @Test
    void missingSecretSinkFailsClosed() throws Exception {
        Path root = serverRoot();
        EnforcementGate gate = EnforcementGate.open(root, root.resolve("plugins/EvosLabs"), System::currentTimeMillis, null);
        Decision decision = gate.authorize(new Operation.SecretSet("api_key", "value"));
        assertFalse(decision.allowed());
        assertEquals("SECRET_STORE_UNAVAILABLE", decision.code());
    }
}
