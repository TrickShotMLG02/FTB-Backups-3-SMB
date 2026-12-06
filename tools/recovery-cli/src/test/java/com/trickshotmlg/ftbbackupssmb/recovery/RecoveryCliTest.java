package com.trickshotmlg.ftbbackupssmb.recovery;

import com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventory;
import com.trickshotmlg.ftbbackupssmb.integration.SmbArchivalWorkflow;
import com.trickshotmlg.ftbbackupssmb.storage.FileMetadata;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryCliTest {
    static final String TEST_VERSION = System.getProperty("ftbbackupssmb.test.version", "test-version");
    @TempDir Path temp;

    @Test void noArgumentsDisplaysImplementedHelpAndHelpVersionDoNotNeedConfig() {
        CliOutput output = run();
        assertEquals(0, output.code);
        assertTrue(output.stdout.contains("Usage: ftbbackupssmb-recovery"));
        assertTrue(output.stdout.contains("list"));
        assertTrue(output.stdout.contains("info <archive>"));
        assertTrue(output.stdout.contains("verify <archive>"));
        assertTrue(output.stdout.contains("prepare <archive> --output-parent <path>"));
        assertFalse(output.stdout.contains("download"));
        Path missing = temp.resolve("does-not-exist.toml");
        assertEquals(0, run("--config", missing.toString(), "--help").code);
        CliOutput version = run("--version", "--config", missing.toString());
        assertEquals(0, version.code);
        assertTrue(version.stdout.contains(TEST_VERSION));
    }

    @Test void parserUsesDefaultAndExplicitConfigPaths() throws Exception {
        RecoveryArguments parsed = RecoveryArguments.parse(new String[0], temp);
        assertEquals(temp.resolve("config/ftbbackupssmb.toml"), parsed.configPath());
        assertFalse(parsed.configSpecified());
        parsed = RecoveryArguments.parse(new String[]{"--config", "other/server.toml", "list"}, temp);
        assertEquals(temp.resolve("other/server.toml"), parsed.configPath());
        assertEquals(List.of("list"), parsed.positionalArguments());
    }

    @Test void validatesCommandArityOptionsAndPortableArchiveNamesBeforeConfigAccess() throws Exception {
        assertEquals(2, run("list", "extra").code);
        assertEquals(2, run("info").code);
        assertEquals(2, run("verify", "a.zip", "extra").code);
        assertEquals(2, run("info", "../a.zip").code);
        assertEquals(2, run("verify", "a.zip.part").code);
        assertEquals(2, run("info", "folder\\a.zip").code);
        assertEquals(2, run("prepare").code);
        assertEquals(2, run("prepare", "safe.zip").code);
        assertEquals(2, run("prepare", "safe.zip", "--output-parent").code);
        assertEquals(2, run("prepare", "safe.zip", "--output-parent", "first", "--output-parent", "second").code);
        assertEquals(2, run("prepare", "../unsafe.zip", "--output-parent", "out").code);
        assertEquals(2, run("prepare", "safe.zip", "--output-parent", "out", "extra").code);
        RecoveryArguments prepared = RecoveryArguments.parse(new String[]{"--config", "config with spaces.toml",
                "prepare", "survival world.zip", "--output-parent", "recovery output"}, temp);
        assertEquals(List.of("prepare", "survival world.zip", "--output-parent", "recovery output"), prepared.positionalArguments());
        assertEquals(temp.resolve("config with spaces.toml"), prepared.configPath());
        assertEquals(2, run("--unknown").code);
        assertEquals(2, run("--config").code);
        assertEquals(2, run("--config", "first", "--config", "second", "list").code);
        assertEquals(2, run("not-implemented").code);
    }

    @Test void listReportsManagedUnmanagedAndEmptyInventoryWithoutClaimingHashVerification() throws Exception {
        InMemoryStorage remote = new InMemoryStorage();
        byte[] managed = "managed archive bytes".getBytes(StandardCharsets.UTF_8);
        remote.put("managed backup.zip", managed);
        register(remote, "managed backup.zip", managed);
        assertEquals(com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry.Status.MANAGED_SIZE_MATCH,
                new RemoteBackupInventory(remote.handle()).scan(RemotePath.of("")).entries().stream()
                        .filter(entry -> entry.path().toString().equals("managed backup.zip")).findFirst().orElseThrow().status());
        remote.put("loose.zip", "unmanaged zip bytes".getBytes(StandardCharsets.UTF_8));

        CliOutput listed = runWith(remote, "list");
        assertEquals(0, listed.code, listed.stderr);
        assertTrue(listed.stdout.contains("managed backup.zip"));
        assertTrue(listed.stdout.contains("unmanaged archive"));
        assertTrue(listed.stdout.contains("managed; recorded size matches observed size"), listed.stdout);
        assertTrue(listed.stdout.contains("not SHA-256 verified"));

        CliOutput empty = runWith(new InMemoryStorage(), "list");
        assertEquals(0, empty.code);
        assertTrue(empty.stdout.contains("No backup ZIP archives found"));
    }

    @Test void infoSupportsQuotedShellFilenameAndSeparatesRecordedFromObservedValues() throws Exception {
        InMemoryStorage remote = new InMemoryStorage();
        byte[] contents = "quoted-name archive".getBytes(StandardCharsets.UTF_8);
        remote.put("survival world.zip", contents);
        remote.put("loose.zip", new byte[]{8, 9});
        register(remote, "survival world.zip", contents);

        CliOutput info = runWith(remote, "info", "survival world.zip");
        assertEquals(0, info.code, info.stderr);
        assertTrue(info.stdout.contains("Archive: survival world.zip"));
        assertTrue(info.stdout.contains("Observed remote size: " + contents.length + " bytes"));
        assertTrue(info.stdout.contains("Recorded size: " + contents.length + " bytes"), info.stdout);
        assertTrue(info.stdout.contains("Recorded SHA-256:"));
        assertTrue(info.stdout.contains("recorded, not verified"));
        assertTrue(info.stdout.contains("Content integrity: not checked"));

        CliOutput unmanaged = runWith(remote, "info", "loose.zip");
        assertEquals(0, unmanaged.code);
        assertTrue(unmanaged.stdout.contains("unmanaged; no trusted record"));
        assertTrue(unmanaged.stdout.contains("Recorded size, owner, completion and SHA-256: unavailable"));
    }

    @Test void verifyPrintsExpectedAndActualValuesAndReturnsIntegrityFailureOnDigestMismatch() throws Exception {
        InMemoryStorage remote = new InMemoryStorage();
        byte[] bytes = "verified payload".getBytes(StandardCharsets.UTF_8);
        remote.put("world.zip", bytes);
        register(remote, "world.zip", bytes);

        CliOutput verified = runWith(remote, "verify", "world.zip");
        assertEquals(0, verified.code, verified.stderr);
        assertTrue(verified.stdout.contains("Verification: verified: byte count and SHA-256 match"));
        assertTrue(verified.stdout.contains("Expected SHA-256:"));
        assertTrue(verified.stdout.contains("Actual SHA-256:"));
        assertTrue(verified.stdout.contains("ZIP validity and restorability were not checked"));

        remote.put("world.zip", "verified payloae".getBytes(StandardCharsets.UTF_8));
        CliOutput mismatch = runWith(remote, "verify", "world.zip");
        assertEquals(6, mismatch.code);
        assertTrue(mismatch.stdout.contains("SHA-256 digest mismatch"));
    }

    @Test void verifyRejectsUnmanagedAndMissingArchives() throws Exception {
        InMemoryStorage remote = new InMemoryStorage();
        remote.put("loose.zip", new byte[]{1, 2, 3});
        CliOutput unmanaged = runWith(remote, "verify", "loose.zip");
        assertEquals(5, unmanaged.code);
        assertTrue(unmanaged.stdout.contains("rejected: archive is unmanaged"));
        CliOutput missing = runWith(remote, "verify", "missing.zip");
        assertEquals(5, missing.code);
        assertTrue(missing.stderr.contains("not present"));
    }

    @Test void incompleteInventoriesPreservePartialResultsAndReturnStorageOrAuthenticationCodes() throws Exception {
        InMemoryStorage partial = new InMemoryStorage();
        partial.put("visible.zip", new byte[]{1, 2});
        partial.listFailure = StorageException.Kind.OTHER;
        CliOutput incomplete = runWith(partial, "list");
        assertEquals(4, incomplete.code);
        assertTrue(incomplete.stdout.contains("INCOMPLETE"));
        assertTrue(incomplete.stdout.contains("results may be partial"));

        InMemoryStorage unauthenticated = new InMemoryStorage();
        unauthenticated.listFailure = StorageException.Kind.AUTHENTICATION_FAILED;
        CliOutput auth = runWith(unauthenticated, "list");
        assertEquals(3, auth.code);
        assertTrue(auth.stdout.contains("INCOMPLETE"));
    }

    @Test void verificationDistinguishesStreamedSizeMismatch() throws Exception {
        InMemoryStorage remote = new InMemoryStorage();
        byte[] expected = new byte[]{1, 2, 3};
        remote.put("size.zip", expected);
        register(remote, "size.zip", expected);
        remote.put("size.zip", new byte[]{1, 2, 3, 4});
        CliOutput mismatch = runWith(remote, "verify", "size.zip");
        assertEquals(6, mismatch.code);
        assertTrue(mismatch.stdout.contains("failed: streamed byte count mismatch"));
        assertTrue(mismatch.stdout.contains("Expected bytes: 3 bytes"));
        assertTrue(mismatch.stdout.contains("Actual streamed bytes: unavailable"));
    }

    @Test void authenticationAndCleanupFailuresAreSafeAndCleanupIsReportedSeparately() throws Exception {
        var authCli = cli((configuration) -> { throw new StorageException(StorageException.Kind.AUTHENTICATION_FAILED,
                "password=disposable-secret", null); });
        CliOutput auth = execute(authCli, withConfig("list"));
        assertEquals(3, auth.code);
        assertFalse(auth.stdout.contains("disposable-secret"));
        assertFalse(auth.stderr.contains("disposable-secret"));
        assertTrue(auth.stderr.contains("SMB authentication failed"));

        InMemoryStorage storage = new InMemoryStorage();
        storage.put("good.zip", new byte[]{1, 2});
        register(storage, "good.zip", new byte[]{1, 2});
        storage.closeFailure = true;
        CliOutput cleanup = execute(cli(ignored -> storage.handle()), withConfig("verify", "good.zip"));
        assertEquals(8, cleanup.code);
        assertTrue(cleanup.stdout.contains("Verification: verified"));
        assertTrue(cleanup.stderr.contains("Cleanup warning:"));
    }

    @Test void environmentPasswordLookupIsLazyAndUsesInjectedEnvironment() throws Exception {
        CliHarness noStorage = cli(ignored -> { fail("help must not open SMB"); return null; });
        assertEquals(0, execute(noStorage, "--help").code);
        assertEquals(0, execute(noStorage, "--version").code);
        InMemoryStorage storage = new InMemoryStorage();
        storage.put("x.zip", new byte[]{1});
        register(storage, "x.zip", new byte[]{1});
        CliHarness environmentCli = cliWithFactory(ignored -> storage.handle(),
                name -> name.equals("RECOVERY_SECRET") ? "injected-env-password" : null);
        CliOutput verified = execute(environmentCli, "--config", writeConfig("RECOVERY_SECRET").toString(), "verify", "x.zip");
        assertEquals(0, verified.code, verified.stderr);
        assertFalse(verified.stdout.contains("injected-env-password"));
        assertFalse(verified.stderr.contains("injected-env-password"));
    }

    @Test void prepareRejectsMissingOutputDirectoryBeforeOpeningStorage() throws Exception {
        CliHarness noStorage = cli(ignored -> { fail("invalid output parent must be rejected before SMB access"); return null; });
        int code = execute(noStorage, "--config", writeConfig().toString(), "prepare", "safe.zip",
                "--output-parent", temp.resolve("does not exist").toString()).code;
        assertEquals(7, code);
    }

    private CliOutput run(String... args) { return execute(cli(ignored -> new InMemoryStorage()), args); }

    private CliOutput runWith(InMemoryStorage storage, String... args) throws Exception {
        return execute(cli(ignored -> storage.handle()), withConfig(args));
    }

    private String[] withConfig(String... args) throws Exception {
        String[] result = new String[args.length + 2];
        result[0] = "--config"; result[1] = writeConfig().toString();
        System.arraycopy(args, 0, result, 2, args.length);
        return result;
    }

    private CliHarness cli(SmbArchivalWorkflow.StorageFactory factory) {
        return cliWithFactory(factory, ignored -> null);
    }

    private CliHarness cliWithFactory(SmbArchivalWorkflow.StorageFactory factory, java.util.function.Function<String, String> env) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8);
        return new CliHarness(stdout, stderr,
                new RecoveryCli(out, err, TEST_VERSION, temp, new RecoveryConfigurationLoader(), env, factory));
    }

    private CliOutput execute(CliHarness cli, String... args) {
        int code = cli.delegate.execute(args);
        return new CliOutput(code, cli.stdout.toString(StandardCharsets.UTF_8), cli.stderr.toString(StandardCharsets.UTF_8));
    }

    private Path writeConfig() throws Exception { return writeConfig(""); }
    private Path writeConfig(String envName) throws Exception {
        return Files.writeString(temp.resolve("ftbbackupssmb.toml"), """
                [smb]
                host = "localhost"
                share = "backups"
                directory = "cli-tests"
                username = "test-user"
                password_env = "%s"
                password = "direct-disposable-secret"
                """.formatted(envName));
    }

    private static void register(InMemoryStorage storage, String name, byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        String sha = java.util.HexFormat.of().formatHex(digest);
        new BackupOwnershipStore(storage, RemotePath.of(""), "test-owner")
                .publish(new ManagedBackup("test-owner", RemotePath.of(name), Instant.parse("2026-01-02T03:04:05Z"), bytes.length, sha));
    }

    private record CliOutput(int code, String stdout, String stderr) { }
    private record CliHarness(ByteArrayOutputStream stdout, ByteArrayOutputStream stderr, RecoveryCli delegate) { }

    /** Small deterministic storage fixture for the shared service; each command still receives and closes a handle. */
    static final class InMemoryStorage implements Storage {
        private final Map<String, byte[]> files = new HashMap<>();
        private final List<String> directories = new ArrayList<>(List.of(""));
        private boolean closed;
        boolean closeFailure;
        private StorageException.Kind listFailure;

        InMemoryStorage() { }
        private InMemoryStorage(Map<String, byte[]> files, List<String> directories, boolean closeFailure, StorageException.Kind listFailure) {
            this.files.putAll(files);
            this.directories.clear(); this.directories.addAll(directories);
            this.closeFailure = closeFailure;
            this.listFailure = listFailure;
        }
        InMemoryStorage handle() { return new InMemoryStorage(files, directories, closeFailure, listFailure); }

        void put(String path, byte[] bytes) { files.put(path, bytes.clone()); parentDirectories(path); }
        @Override public InputStream openInput(RemotePath path) throws StorageException {
            ensureOpen(); byte[] bytes = files.get(path.toString());
            if (bytes == null) throw new StorageException(StorageException.Kind.NOT_FOUND, "missing", null);
            return new ByteArrayInputStream(bytes.clone());
        }
        @Override public OutputStream openOutput(RemotePath path) throws StorageException { return openOutput(path, true); }
        @Override public OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException {
            if (!overwrite && files.containsKey(path.toString())) throw new StorageException(StorageException.Kind.ALREADY_EXISTS, "exists", null);
            return new ByteArrayOutputStream() {
                @Override public void close() { put(path.toString(), toByteArray()); }
            };
        }
        @Override public boolean exists(RemotePath path) { return path.isRoot() || directories.contains(path.toString()) || files.containsKey(path.toString()); }
        @Override public Optional<FileMetadata> metadata(RemotePath path) {
            String key = path.toString();
            if (files.containsKey(key)) return Optional.of(new FileMetadata(path, false, files.get(key).length, Instant.EPOCH));
            return directories.contains(key) ? Optional.of(new FileMetadata(path, true, -1, Instant.EPOCH)) : Optional.empty();
        }
        @Override public List<FileMetadata> list(RemotePath directory) throws StorageException {
            if (listFailure != null) throw new StorageException(listFailure, "injected list failure", null);
            List<FileMetadata> result = new ArrayList<>();
            for (String file : files.keySet()) if (parent(file).equals(directory.toString())) result.add(metadata(RemotePath.of(file)).orElseThrow());
            for (String dir : directories) if (!dir.isEmpty() && parent(dir).equals(directory.toString()))
                result.add(new FileMetadata(RemotePath.of(dir), true, -1, Instant.EPOCH));
            return result;
        }
        @Override public void createDirectories(RemotePath directory) { ensureDirectory(directory.toString()); }
        @Override public void delete(RemotePath path) { files.remove(path.toString()); directories.remove(path.toString()); }
        @Override public void move(RemotePath source, RemotePath target) throws StorageException { move(source, target, false); }
        @Override public void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException {
            byte[] data = files.remove(source.toString());
            if (data == null) throw new StorageException(StorageException.Kind.NOT_FOUND, "missing", null);
            if (!overwrite && files.containsKey(target.toString())) throw new StorageException(StorageException.Kind.ALREADY_EXISTS, "exists", null);
            put(target.toString(), data);
        }
        @Override public void close() throws StorageException {
            closed = true;
            if (closeFailure) throw new StorageException("close failed");
        }
        private void ensureOpen() throws StorageException { if (closed) throw new StorageException(StorageException.Kind.CLOSED, "closed", null); }
        private void parentDirectories(String path) {
            int slash = path.lastIndexOf('/');
            if (slash >= 0) ensureDirectory(path.substring(0, slash));
        }
        private void ensureDirectory(String path) {
            if (path.isEmpty() || directories.contains(path)) return;
            int slash = path.lastIndexOf('/');
            if (slash >= 0) ensureDirectory(path.substring(0, slash));
            directories.add(path);
        }
        private static String parent(String path) { int slash = path.lastIndexOf('/'); return slash < 0 ? "" : path.substring(0, slash); }
    }
}
