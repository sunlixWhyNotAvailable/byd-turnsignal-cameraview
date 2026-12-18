package com.byd.extend;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPrivateKeySpec;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class LocalAdbKeysTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void persistedIdentityStillSignsAdbTokensAndTlsCertificate() throws Exception {
        for (KeyPair original : new KeyPair[]{generate(RSAKeyGenParameterSpec.F4),
                withoutCrt(generate(RSAKeyGenParameterSpec.F0))}) {
            File directory = temporary.newFolder();
            Files.write(new File(directory, "adb_key.priv").toPath(), original.getPrivate().getEncoded());
            Files.write(new File(directory, "adb_key.pub").toPath(), original.getPublic().getEncoded());
            KeyPair loaded = LocalAdbClient.loadOrCreateKeys(directory);
            assertIdentityUnchanged(directory, original, loaded);
            assertEquals(original.getPrivate() instanceof RSAPrivateCrtKey,
                    loaded.getPrivate() instanceof RSAPrivateCrtKey);
            assertAdbSignature(original, loaded);
            X509Certificate certificate = AdbTlsIdentity.load(directory).certificate;
            certificate.verify(original.getPublic());
            assertArrayEquals(original.getPublic().getEncoded(), certificate.getPublicKey().getEncoded());
            AdbTlsIdentity reopened = AdbTlsIdentity.load(directory);
            assertEquals(certificate, reopened.certificate);
            assertIdentityUnchanged(directory, original, reopened.keyPair);
            assertAdbSignature(original, reopened.keyPair);
        }
    }

    @Test public void nonCrtRecoveryPublishesOnlyAProvenPublicKey() throws Exception {
        File directory = temporary.newFolder();
        File priv = new File(directory, "adb_key.priv");
        File pub = new File(directory, "adb_key.pub");
        KeyPair original = withoutCrt(generate(RSAKeyGenParameterSpec.F4));
        Files.write(priv.toPath(), original.getPrivate().getEncoded());
        assertIdentityUnchanged(directory, original, LocalAdbClient.loadOrCreateKeys(directory));

        // This private key has no stored public exponent. The F4 candidate has the correct modulus
        // but cannot verify its signature, so recovery must leave both files untouched.
        KeyPair other = withoutCrt(generate(RSAKeyGenParameterSpec.F0));
        Files.delete(pub.toPath());
        Files.write(priv.toPath(), other.getPrivate().getEncoded());
        assertThrows(IOException.class, () -> LocalAdbClient.loadOrCreateKeys(directory));
        assertFalse(pub.exists());
        assertArrayEquals(other.getPrivate().getEncoded(), Files.readAllBytes(priv.toPath()));
    }

    @Test public void changedNonCrtPairIsRecheckedWithoutReplacingEitherFile() throws Exception {
        File directory = temporary.newFolder();
        File priv = new File(directory, "adb_key.priv");
        File pub = new File(directory, "adb_key.pub");
        KeyPair original = withoutCrt(generate(RSAKeyGenParameterSpec.F4));
        KeyPair other = withoutCrt(generate(RSAKeyGenParameterSpec.F4));
        Files.write(priv.toPath(), original.getPrivate().getEncoded());
        Files.write(pub.toPath(), original.getPublic().getEncoded());
        assertAdbSignature(original, LocalAdbClient.loadOrCreateKeys(directory));
        Files.write(priv.toPath(), other.getPrivate().getEncoded());
        assertThrows(IOException.class, () -> LocalAdbClient.loadOrCreateKeys(directory));
        assertArrayEquals(other.getPrivate().getEncoded(), Files.readAllBytes(priv.toPath()));
        assertArrayEquals(original.getPublic().getEncoded(), Files.readAllBytes(pub.toPath()));

        Files.write(priv.toPath(), original.getPrivate().getEncoded());
        assertAdbSignature(original, LocalAdbClient.loadOrCreateKeys(directory));
        Files.write(pub.toPath(), other.getPublic().getEncoded());
        assertThrows(IOException.class, () -> AdbTlsIdentity.load(directory));
        assertArrayEquals(original.getPrivate().getEncoded(), Files.readAllBytes(priv.toPath()));
        assertArrayEquals(other.getPublic().getEncoded(), Files.readAllBytes(pub.toPath()));
    }

    @Test public void matchingButUndersizedRsaPairCannotBeUsedForAdb() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        KeyPair small = generator.generateKeyPair();
        File directory = temporary.newFolder();
        Files.write(new File(directory, "adb_key.priv").toPath(), small.getPrivate().getEncoded());
        Files.write(new File(directory, "adb_key.pub").toPath(), small.getPublic().getEncoded());
        assertThrows(IOException.class, () -> LocalAdbClient.loadOrCreateKeys(directory));
    }

    @Test public void newlyCreatedIdentitySurvivesReload() throws Exception {
        File directory = temporary.newFolder();
        KeyPair created = LocalAdbClient.loadOrCreateKeys(directory);
        KeyPair loaded = LocalAdbClient.loadOrCreateKeys(directory);
        assertIdentityUnchanged(directory, created, loaded);
        assertAdbSignature(created, loaded);
        Files.write(new File(directory, "adb_tls_certificate.der").toPath(), new byte[]{1, 2, 3});
        java.util.List<String> events = new java.util.ArrayList<>();
        AdbTlsIdentity repaired = AdbTlsIdentity.load(directory, (name, fields) -> events.add(name));
        assertEquals(java.util.Collections.singletonList("adb_tls_certificate_rebuild"), events);
        repaired.certificate.verify(created.getPublic());
        assertIdentityUnchanged(directory, created, repaired.keyPair);
    }

    @Test public void restoresMissingPublicCacheUsingSavedPrivateIdentityAndExponent() throws Exception {
        KeyPair original = generate(RSAKeyGenParameterSpec.F0);
        File directory = temporary.newFolder();
        Files.write(new File(directory, "adb_key.priv").toPath(), original.getPrivate().getEncoded());
        KeyPair loaded = LocalAdbClient.loadOrCreateKeys(directory);
        assertIdentityUnchanged(directory, original, loaded);
        assertEquals(RSAKeyGenParameterSpec.F0, ((RSAPublicKey) loaded.getPublic()).getPublicExponent());
        assertAdbSignature(original, loaded);
    }

    @Test public void repairsCorruptOrMismatchedPublicCacheWithoutReplacingPrivateKey() throws Exception {
        File renameSource = temporary.newFile();
        File renameTarget = temporary.newFile();
        // AndroidX AtomicFile uses renameTo over an existing file, which Windows does not support.
        assumeTrue("Host filesystem cannot exercise AtomicFile replacement", renameSource.renameTo(renameTarget));
        KeyPair original = generate(RSAKeyGenParameterSpec.F0);
        KeyPair unrelated = generate(RSAKeyGenParameterSpec.F4);
        byte[][] publicInputs = {{1, 2, 3}, unrelated.getPublic().getEncoded(), new byte[16385]};
        for (byte[] publicInput : publicInputs) {
            File directory = temporary.newFolder();
            Files.write(new File(directory, "adb_key.priv").toPath(), original.getPrivate().getEncoded());
            Files.write(new File(directory, "adb_key.pub").toPath(), publicInput);
            KeyPair loaded = LocalAdbClient.loadOrCreateKeys(directory);
            assertIdentityUnchanged(directory, original, loaded);
            assertEquals(RSAKeyGenParameterSpec.F0, ((RSAPublicKey) loaded.getPublic()).getPublicExponent());
            assertAdbSignature(original, loaded);
        }
    }

    @Test public void corruptPrivateKeyIsNeverReplaced() throws Exception {
        File directory = temporary.newFolder();
        byte[] corrupt = {1, 2, 3};
        byte[] publicKey = generate(RSAKeyGenParameterSpec.F4).getPublic().getEncoded();
        Files.write(new File(directory, "adb_key.priv").toPath(), corrupt);
        Files.write(new File(directory, "adb_key.pub").toPath(), publicKey);
        assertThrows(IOException.class, () -> LocalAdbClient.loadOrCreateKeys(directory));
        assertArrayEquals(corrupt, Files.readAllBytes(new File(directory, "adb_key.priv").toPath()));
        assertArrayEquals(publicKey, Files.readAllBytes(new File(directory, "adb_key.pub").toPath()));
    }

    @Test public void orphanPublicKeyDoesNotGenerateReplacementIdentity() throws Exception {
        File directory = temporary.newFolder();
        byte[] publicKey = generate(RSAKeyGenParameterSpec.F4).getPublic().getEncoded();
        Files.write(new File(directory, "adb_key.pub").toPath(), publicKey);
        assertThrows(IOException.class, () -> LocalAdbClient.loadOrCreateKeys(directory));
        assertFalse(new File(directory, "adb_key.priv").exists());
        assertArrayEquals(publicKey, Files.readAllBytes(new File(directory, "adb_key.pub").toPath()));
    }

    private static KeyPair withoutCrt(KeyPair pair) throws Exception {
        RSAPrivateKey rsa = (RSAPrivateKey) pair.getPrivate();
        return new KeyPair(pair.getPublic(), KeyFactory.getInstance("RSA").generatePrivate(
                new RSAPrivateKeySpec(rsa.getModulus(), rsa.getPrivateExponent())));
    }

    private static KeyPair generate(java.math.BigInteger exponent) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(new RSAKeyGenParameterSpec(2048, exponent));
        return generator.generateKeyPair();
    }

    private static void assertIdentityUnchanged(File directory, KeyPair original, KeyPair loaded)
            throws Exception {
        assertArrayEquals(original.getPrivate().getEncoded(),
                Files.readAllBytes(new File(directory, "adb_key.priv").toPath()));
        assertArrayEquals(original.getPublic().getEncoded(),
                Files.readAllBytes(new File(directory, "adb_key.pub").toPath()));
        assertArrayEquals(original.getPublic().getEncoded(), loaded.getPublic().getEncoded());
        assertEquals(AdbKeyFormatter.formatPublicKey((RSAPublicKey) original.getPublic()),
                AdbKeyFormatter.formatPublicKey((RSAPublicKey) loaded.getPublic()));
    }

    private static void assertAdbSignature(KeyPair original, KeyPair loaded) throws Exception {
        byte[] challenge = "ADB persisted-key regression".getBytes(StandardCharsets.UTF_8);
        byte[] token = MessageDigest.getInstance("SHA-1").digest(challenge);
        byte[] signedToken = LocalAdbClient.signToken(loaded.getPrivate(), token);
        Signature verifier = Signature.getInstance("SHA1withRSA");
        verifier.initVerify(original.getPublic());
        verifier.update(challenge);
        assertTrue(verifier.verify(signedToken));
    }
}
