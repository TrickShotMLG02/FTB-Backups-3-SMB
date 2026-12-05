package com.trickshotmlg.ftbbackupssmb.recovery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryCliTest {
    @TempDir Path temp;

    @Test void noArgumentsDisplaysHelp() {
        CliOutput output = run();
        assertEquals(0, output.code);
        assertTrue(output.stdout.contains("Usage: ftbbackupssmb-recovery"));
        assertTrue(output.stdout.contains("Remote recovery operations are not implemented yet."));
        assertFalse(output.stdout.contains(" list"));
    }

    @Test void helpAndVersionDoNotNeedConfiguration() {
        Path missing = temp.resolve("does-not-exist.toml");
        CliOutput help = run("--config", missing.toString(), "--help");
        CliOutput version = run("--version", "--config", missing.toString());
        assertEquals(0, help.code);
        assertEquals(0, version.code);
        assertTrue(version.stdout.contains("ftbbackupssmb-recovery 0.3.0-SNAPSHOT"));
        assertFalse(help.stderr.contains("Configuration file"));
        assertFalse(version.stderr.contains("Configuration file"));
    }

    @Test void parserUsesDefaultConfigRelativeToWorkingDirectory() throws Exception {
        RecoveryArguments parsed = RecoveryArguments.parse(new String[0], temp);
        assertEquals(temp.resolve("config/ftbbackupssmb.toml"), parsed.configPath());
        assertFalse(parsed.configSpecified());
    }

    @Test void parserResolvesExplicitRelativeConfigAgainstWorkingDirectory() throws Exception {
        RecoveryArguments parsed = RecoveryArguments.parse(new String[]{"--config", "other/server.toml", "--help"}, temp);
        assertEquals(temp.resolve("other/server.toml"), parsed.configPath());
        assertTrue(parsed.configSpecified());
        assertTrue(parsed.help());
    }

    @Test void parserAcceptsAbsoluteConfigPath() throws Exception {
        Path config = temp.resolve("custom.toml").toAbsolutePath();
        RecoveryArguments parsed = RecoveryArguments.parse(new String[]{"--config", config.toString()}, temp);
        assertEquals(config, parsed.configPath());
    }

    @Test void rejectsUnknownCommandsAndOptions() {
        assertEquals(2, run("list").code);
        assertEquals(2, run("--unknown").code);
        assertEquals(2, run("--help", "extra").code);
        assertTrue(run("li\nst").stderr.contains("Unknown command: list"));
    }

    @Test void rejectsMissingDuplicateAndConflictingOptions() {
        assertEquals(2, run("--config").code);
        assertEquals(2, run("--config", "first.toml", "--config", "second.toml").code);
        assertEquals(2, run("--help", "--version").code);
        assertEquals(2, run("--config", "--help").code);
    }

    @Test void configAloneIsNotReportedAsAnImplementedOperation() {
        CliOutput output = run("--config", "server.toml");
        assertEquals(2, output.code);
        assertTrue(output.stderr.contains("No command was specified"));
    }

    private CliOutput run(String... args) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            int code = new RecoveryCli(out, err, "0.3.0-SNAPSHOT", temp).execute(args);
            return new CliOutput(code, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
        }
    }

    private record CliOutput(int code, String stdout, String stderr) { }
}
