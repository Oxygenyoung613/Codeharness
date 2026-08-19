package com.paicli.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Resolves small Runtime deployment settings without loading credentials into
 * logs or mutating process environment.
 *
 * <p>The precedence is intentionally stable: JVM system property, process
 * environment, project {@code .env}, then user {@code .env}. Runtime-specific
 * values are not stored in {@code ~/.paicli/config.json}, whose schema is for
 * model-provider configuration.</p>
 */
public final class RuntimeConfigResolver {
    private RuntimeConfigResolver() {
    }

    public static String resolve(String propertyName, String environmentName) {
        Path projectEnv = Path.of("").toAbsolutePath().normalize().resolve(".env");
        Path userEnv = Path.of(System.getProperty("user.home"), ".env");
        return resolve(propertyName, environmentName, projectEnv, userEnv);
    }

    static String resolve(String propertyName, String environmentName, Path projectEnv, Path userEnv) {
        String property = blankToNull(System.getProperty(propertyName));
        if (property != null) {
            return property;
        }
        String environment = blankToNull(System.getenv(environmentName));
        if (environment != null) {
            return environment;
        }
        for (Path file : distinct(projectEnv, userEnv)) {
            String fromFile = readDotEnv(file, environmentName);
            if (fromFile != null) {
                return fromFile;
            }
        }
        return null;
    }

    private static Set<Path> distinct(Path projectEnv, Path userEnv) {
        Set<Path> files = new LinkedHashSet<>();
        if (projectEnv != null) {
            files.add(projectEnv.toAbsolutePath().normalize());
        }
        if (userEnv != null) {
            files.add(userEnv.toAbsolutePath().normalize());
        }
        return files;
    }

    private static String readDotEnv(Path file, String expectedKey) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            for (String rawLine : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = rawLine == null ? "" : rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring("export ".length()).trim();
                }
                int separator = line.indexOf('=');
                if (separator <= 0 || !expectedKey.equals(line.substring(0, separator).trim())) {
                    continue;
                }
                return unquote(blankToNull(line.substring(separator + 1)));
            }
        } catch (IOException ignored) {
            // A deployment diagnostic must not make a missing/unreadable .env fatal.
        }
        return null;
    }

    private static String unquote(String value) {
        if (value == null || value.length() < 2) {
            return value;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' || first == '\'') && first == last) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
