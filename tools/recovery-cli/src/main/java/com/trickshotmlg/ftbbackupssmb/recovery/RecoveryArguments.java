package com.trickshotmlg.ftbbackupssmb.recovery;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Parsed global options; parsing never reads configuration or resolves credentials. */
record RecoveryArguments(boolean help, boolean version, Path configPath, boolean configSpecified,
                         List<String> positionalArguments) {
    private static final Path DEFAULT_CONFIG = Path.of("config", "ftbbackupssmb.toml");

    RecoveryArguments {
        Objects.requireNonNull(configPath);
        positionalArguments = List.copyOf(positionalArguments);
    }

    static RecoveryArguments parse(String[] arguments, Path workingDirectory) throws ArgumentException {
        Objects.requireNonNull(arguments);
        Path cwd = Objects.requireNonNull(workingDirectory).toAbsolutePath().normalize();
        Path config = cwd.resolve(DEFAULT_CONFIG).normalize();
        boolean configSpecified = false;
        boolean help = false;
        boolean version = false;
        List<String> positional = new ArrayList<>();

        for (int i = 0; i < arguments.length; i++) {
            String argument = Objects.requireNonNull(arguments[i]);
            switch (argument) {
                case "--help", "-h" -> {
                    if (help) throw new ArgumentException("Help option was specified more than once");
                    help = true;
                }
                case "--version" -> {
                    if (version) throw new ArgumentException("Version option was specified more than once");
                    version = true;
                }
                case "--config" -> {
                    if (configSpecified) throw new ArgumentException("--config may be specified only once");
                    if (i + 1 >= arguments.length || arguments[i + 1].startsWith("--"))
                        throw new ArgumentException("--config requires a path");
                    String configuredPath = arguments[++i];
                    if (configuredPath.isBlank()) throw new ArgumentException("--config requires a nonempty path");
                    Path path;
                    try { path = Path.of(configuredPath); }
                    catch (RuntimeException invalidPath) { throw new ArgumentException("--config path is invalid"); }
                    config = (path.isAbsolute() ? path : cwd.resolve(path)).toAbsolutePath().normalize();
                    configSpecified = true;
                }
                case "--output-parent" -> {
                    if (i + 1 >= arguments.length || arguments[i + 1].startsWith("--"))
                        throw new ArgumentException("--output-parent requires a path");
                    positional.add(argument);
                    String outputPath = arguments[++i];
                    if (outputPath.isBlank()) throw new ArgumentException("--output-parent requires a nonempty path");
                    positional.add(outputPath);
                }
                default -> {
                    if (argument.startsWith("-")) throw new ArgumentException("Unknown option: " + safe(argument));
                    positional.add(argument);
                }
            }
        }

        if (help && version) throw new ArgumentException("--help and --version cannot be combined");
        if ((help || version) && !positional.isEmpty())
            throw new ArgumentException("Unexpected argument: " + safe(positional.getFirst()));
        return new RecoveryArguments(help, version, config, configSpecified, positional);
    }

    private static String safe(String value) {
        StringBuilder safe = new StringBuilder();
        value.codePoints().filter(codePoint -> !Character.isISOControl(codePoint))
                .limit(128).forEach(safe::appendCodePoint);
        return safe.toString();
    }

    static final class ArgumentException extends Exception {
        ArgumentException(String message) { super(message); }
    }
}
