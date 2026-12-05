package com.trickshotmlg.ftbbackupssmb.recovery;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Objects;

/** Small testable entry boundary; it does not terminate the process or load configuration for help/version. */
public final class RecoveryCli {
    private final PrintStream out;
    private final PrintStream err;
    private final String version;
    private final Path workingDirectory;

    public RecoveryCli(PrintStream out, PrintStream err, String version, Path workingDirectory) {
        this.out = Objects.requireNonNull(out);
        this.err = Objects.requireNonNull(err);
        this.version = Objects.requireNonNull(version);
        this.workingDirectory = Objects.requireNonNull(workingDirectory).toAbsolutePath().normalize();
    }

    public int execute(String... arguments) {
        RecoveryArguments parsed;
        try { parsed = RecoveryArguments.parse(arguments, workingDirectory); }
        catch (RecoveryArguments.ArgumentException invalid) {
            err.println("Error: " + invalid.getMessage());
            err.println("Run 'ftbbackupssmb-recovery --help' for usage.");
            return RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
        }

        if (arguments.length == 0 || parsed.help()) {
            printHelp();
            return RecoveryExitCode.SUCCESS.value();
        }
        if (parsed.version()) {
            out.println("ftbbackupssmb-recovery " + version);
            return RecoveryExitCode.SUCCESS.value();
        }
        if (!parsed.positionalArguments().isEmpty()) {
            err.println("Error: Unknown command: " + safe(parsed.positionalArguments().getFirst()));
            err.println("No recovery operations are available in this application foundation yet.");
            return RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
        }
        if (parsed.configSpecified()) {
            err.println("Error: No command was specified.");
            return RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value();
        }
        printHelp();
        return RecoveryExitCode.SUCCESS.value();
    }

    private void printHelp() {
        out.println("Usage: ftbbackupssmb-recovery [--config <path>] <option>");
        out.println();
        out.println("Options:");
        out.println("  --help, -h     Show this help.");
        out.println("  --version      Show the application version.");
        out.println("  --config PATH  Select the addon's config/ftbbackupssmb.toml file.");
        out.println();
        out.println("Remote recovery operations are not implemented yet.");
    }

    private static String safe(String value) {
        StringBuilder result = new StringBuilder();
        value.codePoints().filter(codePoint -> !Character.isISOControl(codePoint))
                .limit(128).forEach(result::appendCodePoint);
        return result.toString();
    }
}
