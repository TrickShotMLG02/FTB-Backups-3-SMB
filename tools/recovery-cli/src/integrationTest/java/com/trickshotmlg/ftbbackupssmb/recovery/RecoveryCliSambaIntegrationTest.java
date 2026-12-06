package com.trickshotmlg.ftbbackupssmb.recovery;

import com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import com.trickshotmlg.ftbbackupssmb.integration.SmbArchivalWorkflow;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the installed standalone launcher against disposable Samba storage. */
class RecoveryCliSambaIntegrationTest {
    private static final String USER = "recovery_cli_test";
    private static final String PASSWORD = "recovery-cli-disposable-password";
    private static final String SHARE = "backups";
    @SuppressWarnings("resource")
    private static final GenericContainer<?> SAMBA = new GenericContainer<>(DockerImageName.parse(
            "ghcr.io/dockur/samba:4.23.10@sha256:d8d025664cf6c39bc727309830b71475fdff83499e1eb75f16849cf2c5526cb3"))
            .withExposedPorts(445).withEnv("NAME", SHARE).withEnv("USER", USER).withEnv("PASS", PASSWORD);

    @TempDir Path temp;

    @BeforeAll static void startSamba() { SAMBA.start(); }
    @AfterAll static void stopSamba() { SAMBA.stop(); }

    @Test void packagedLauncherListsInspectsAndVerifiesWithoutChangingRemoteData() throws Exception {
        assertEquals("21", System.getProperty("java.specification.version"), "CLI integration must run with Java 21");
        String remoteDirectory = "recovery-cli-" + UUID.randomUUID();
        SmbAddonSettings settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory,
                "", USER, "", PASSWORD, 5, 15, false, false, VerificationPolicy.SHA256,
                false, true, "recovery-cli", 5, 0, 0);
        Path marker = Files.writeString(temp.resolve("marker.txt"), "recovery-cli-samba-marker");
        Path level = Files.writeString(temp.resolve("level.dat"), "structural level.dat fixture; not Minecraft NBT");
        Path extra = Files.writeString(temp.resolve("extra.txt"), "recovery-cli-custom-extra-marker");
        Path archive = temp.resolve("managed survivor.zip");
        new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new)
                .createArchive(archive, Map.of(level, "world/level.dat", marker, "world/marker.txt",
                        extra, "custom/mod-config.txt"), 6, null, null);
        byte[] original;
        byte[] unmanagedFixture = zip("unmanaged marker");
        List<ManagedBackup> ownershipBefore;
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            try (InputStream input = storage.openInput(RemotePath.of(archive.getFileName().toString()))) {
                original = input.readAllBytes();
            }
            ownershipBefore = new BackupOwnershipStore(storage, RemotePath.of(""), "recovery-cli").list();
            assertEquals(1, ownershipBefore.size());
            try (OutputStream output = storage.openOutput(RemotePath.of("unmanaged fixture.zip"), false)) { output.write(unmanagedFixture); }
        }

        Path config = writeConfig(settings, PASSWORD, "");
        Path launcher = launcher();
        assertTrue(Files.isRegularFile(launcher), "installed launcher missing: " + launcher);
        CliOutput help = run(launcher, temp, "--help");
        CliOutput version = run(launcher, temp, "--version");
        assertEquals(0, help.code, help.stderr);
        assertEquals(0, version.code, version.stderr);
        assertTrue(version.stdout.contains("ftbbackupssmb-recovery " + System.getProperty("ftbbackupssmb.test.version")));
        assertTrue(help.stdout.contains("info <archive>"));

        CliOutput list = run(launcher, temp, "--config", config.toString(), "list");
        assertEquals(0, list.code, list.stderr);
        assertTrue(list.stdout.contains("managed survivor.zip"));
        assertTrue(list.stdout.contains("unmanaged fixture.zip"));
        assertTrue(list.stdout.contains("not SHA-256 verified"));

        CliOutput info = run(launcher, temp, "--config", config.toString(), "info", "managed survivor.zip");
        assertEquals(0, info.code, info.stderr);
        assertTrue(info.stdout.contains("Recorded SHA-256: " + ownershipBefore.getFirst().sha256()));
        CliOutput verified = run(launcher, temp, "--config", config.toString(), "verify", "managed survivor.zip");
        assertEquals(0, verified.code, verified.stderr);
        assertTrue(verified.stdout.contains("Verification: verified"));
        assertTrue(verified.stdout.contains("Actual SHA-256: " + ownershipBefore.getFirst().sha256()));

        Path outputParent = Files.createDirectory(temp.resolve("recovery output with spaces"));
        Path preexisting = Files.createDirectory(outputParent.resolve("existing-recovery"));
        Files.writeString(preexisting.resolve("keep.txt"), "preserve existing recovery");
        Path simulatedServerFile = Files.writeString(temp.resolve("server.properties"), "level-name=world\n");
        String serverPropertiesBefore = Files.readString(simulatedServerFile);
        CliOutput prepared = run(launcher, temp, "--config", config.toString(), "prepare", "managed survivor.zip",
                "--output-parent", outputParent.toString());
        assertEquals(0, prepared.code, prepared.stdout + prepared.stderr);
        assertTrue(prepared.stdout.contains("Activation: not performed"));
        assertTrue(prepared.stdout.contains("World-root candidates:"));
        assertTrue(prepared.stdout.contains("world/"));
        assertTrue(prepared.stdout.contains("World loadability: not tested"));
        assertTrue(prepared.stdout.contains("Disk-space preflight is an estimate"));
        assertTrue(prepared.stdout.contains("Verified archive bytes: " + ownershipBefore.getFirst().size()));
        assertTrue(prepared.stdout.contains("Verified SHA-256: " + ownershipBefore.getFirst().sha256()));
        Path recoveryDirectory;
        try (var children = Files.list(outputParent)) {
            recoveryDirectory = children.filter(path -> path.getFileName().toString().startsWith("ftbbackupssmb-recovery-"))
                    .findFirst().orElseThrow();
        }
        assertTrue(Files.isRegularFile(recoveryDirectory.resolve("READY")));
        assertTrue(Files.readString(recoveryDirectory.resolve("recovery-manifest.json")).contains("managed survivor.zip"));
        assertTrue(Files.readString(recoveryDirectory.resolve("recovery-manifest.json")).contains("SINGLE_CANDIDATE"));
        assertTrue(Files.readString(recoveryDirectory.resolve("recovery-manifest.json")).contains("worldLoadabilityTested"));
        assertEquals("structural level.dat fixture; not Minecraft NBT", Files.readString(recoveryDirectory.resolve("contents/world/level.dat")));
        assertEquals("recovery-cli-samba-marker", Files.readString(recoveryDirectory.resolve("contents/world/marker.txt")));
        assertEquals("recovery-cli-custom-extra-marker", Files.readString(recoveryDirectory.resolve("contents/custom/mod-config.txt")));
        assertEquals("preserve existing recovery", Files.readString(preexisting.resolve("keep.txt")));
        assertEquals(serverPropertiesBefore, Files.readString(simulatedServerFile));
        try (var staged = Files.walk(outputParent)) {
            assertFalse(staged.anyMatch(path -> path.getFileName().toString().startsWith(".ftbbackupssmb-prepare-")));
        }

        CliOutput unmanagedVerify = run(launcher, temp, "--config", config.toString(), "verify", "unmanaged fixture.zip");
        assertEquals(5, unmanagedVerify.code);
        assertTrue(unmanagedVerify.stdout.contains("unmanaged"));

        byte[] replacement = original.clone();
        replacement[replacement.length / 2] ^= 1;
        assertEquals(original.length, replacement.length);
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null));
             OutputStream output = storage.openOutput(RemotePath.of(archive.getFileName().toString()), true)) {
            output.write(replacement);
        }
        CliOutput mismatch = run(launcher, temp, "--config", config.toString(), "verify", "managed survivor.zip");
        assertEquals(6, mismatch.code);
        assertTrue(mismatch.stdout.contains("SHA-256 digest mismatch"));
        CliOutput failedPrepare = run(launcher, temp, "--config", config.toString(), "prepare", "managed survivor.zip",
                "--output-parent", outputParent.toString());
        assertEquals(6, failedPrepare.code, failedPrepare.stdout + failedPrepare.stderr);
        assertTrue(failedPrepare.stderr.contains("SHA-256"));
        assertEquals("recovery-cli-samba-marker", Files.readString(recoveryDirectory.resolve("contents/world/marker.txt")));
        try (var children = Files.list(outputParent)) {
            assertEquals(2, children.count(), "failed preparation must not leave a recovery or staging directory");
        }

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null));
             OutputStream output = storage.openOutput(RemotePath.of(archive.getFileName().toString()), true)) {
            output.write(original);
        }
        CliOutput recovered = run(launcher, temp, "--config", config.toString(), "verify", "managed survivor.zip");
        assertEquals(0, recovered.code, recovered.stderr);
        CliOutput preparedAgain = run(launcher, temp, "--config", config.toString(), "prepare", "managed survivor.zip",
                "--output-parent", outputParent.toString());
        assertEquals(0, preparedAgain.code, preparedAgain.stdout + preparedAgain.stderr);

        CliOutput missing = run(launcher, temp, "--config", config.toString(), "info", "missing.zip");
        assertEquals(5, missing.code);
        assertEquals(2, run(launcher, temp, "--config", config.toString(), "info", "../managed.zip").code);
        CliOutput badCredentials = run(launcher, temp, "--config", writeConfig(settings, "not-the-password", "").toString(), "list");
        assertEquals(3, badCredentials.code, badCredentials.stdout + badCredentials.stderr);
        assertFalse(badCredentials.stdout.contains("not-the-password"));
        assertFalse(badCredentials.stderr.contains("not-the-password"));
        assertFalse(badCredentials.stdout.contains(PASSWORD));
        assertFalse(badCredentials.stderr.contains(PASSWORD));

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertArrayEquals(original, read(storage, archive.getFileName().toString()));
            assertArrayEquals(unmanagedFixture, read(storage, "unmanaged fixture.zip"));
            assertEquals(ownershipBefore, new BackupOwnershipStore(storage, RemotePath.of(""), "recovery-cli").list());
        }
        assertEquals(serverPropertiesBefore, Files.readString(simulatedServerFile));
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original)),
                ownershipBefore.getFirst().sha256());
    }

    private static byte[] read(Storage storage, String name) throws Exception {
        try (InputStream input = storage.openInput(RemotePath.of(name))) { return input.readAllBytes(); }
    }

    private Path writeConfig(SmbAddonSettings settings, String password, String passwordEnv) throws Exception {
        return Files.writeString(temp.resolve("config-" + UUID.randomUUID() + ".toml"), """
                [smb]
                host = "%s"
                port = %d
                share = "%s"
                directory = "%s"
                username = "%s"
                password_env = "%s"
                password = "%s"
                [connection]
                connect_timeout_seconds = 5
                socket_timeout_seconds = 15
                require_signing = false
                require_encryption = false
                [backup]
                verification = "SHA256"
                """.formatted(settings.host(), settings.port(), settings.share(), settings.directory(), USER, passwordEnv, password));
    }

    private Path launcher() {
        String executable = System.getProperty("os.name").toLowerCase().contains("win")
                ? "ftbbackupssmb-recovery.bat" : "ftbbackupssmb-recovery";
        return Path.of("build", "install", "ftbbackupssmb-recovery", "bin", executable).toAbsolutePath().normalize();
    }

    private static CliOutput run(Path launcher, Path workingDirectory, String... arguments) throws Exception {
        List<String> command = new java.util.ArrayList<>();
        if (System.getProperty("os.name").toLowerCase().contains("win")) {
            command.add("cmd.exe"); command.add("/c"); command.add(launcher.toString());
        } else command.add(launcher.toString());
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).directory(workingDirectory.toFile());
        String javaHome = System.getProperty("java.home");
        builder.environment().put("JAVA_HOME", javaHome);
        String path = builder.environment().getOrDefault("PATH", "");
        builder.environment().put("PATH", Path.of(javaHome, "bin") + java.io.File.pathSeparator + path);
        Process process = builder.start();
        boolean finished = process.waitFor(90, TimeUnit.SECONDS);
        if (!finished) { process.destroyForcibly(); fail("Packaged recovery command timed out: " + command.getLast()); }
        String stdout = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        return new CliOutput(process.exitValue(), stdout, stderr);
    }

    private static byte[] zip(String content) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("marker.txt"));
            zip.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private record CliOutput(int code, String stdout, String stderr) { }
}
