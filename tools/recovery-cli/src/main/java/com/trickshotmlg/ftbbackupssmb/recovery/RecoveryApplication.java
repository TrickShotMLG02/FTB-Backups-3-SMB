package com.trickshotmlg.ftbbackupssmb.recovery;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** Standalone application entry point. */
public final class RecoveryApplication {
    private RecoveryApplication() { }

    public static void main(String[] args) {
        System.exit(new RecoveryCli(System.out, System.err, version(), java.nio.file.Path.of("."))
                .execute(args));
    }

    private static String version() {
        Properties properties = new Properties();
        try (InputStream input = RecoveryApplication.class.getResourceAsStream("/ftbbackupssmb-recovery.properties")) {
            if (input == null) return "unknown";
            properties.load(input);
            return properties.getProperty("version", "unknown");
        } catch (IOException ignored) {
            return "unknown";
        }
    }
}
