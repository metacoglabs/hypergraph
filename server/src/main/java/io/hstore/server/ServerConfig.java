// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.server;

import io.hstore.db.DatabaseOptions;
import io.hstore.db.semantic.Encoder;
import io.hstore.db.semantic.HttpEncoder;
import io.hstore.engine.EngineOptions;
import io.hstore.engine.txn.Durability;
import io.hstore.engine.txn.WalMode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;

final class ServerConfig {

    static final String FILE = "hstore.conf";
    private static final long MAX_MEGABYTES = 1L << 24;

    enum Source { DEFAULT, FILE, ENVIRONMENT, COMMAND_LINE }

    private final Map<Setting, String> values = new EnumMap<>(Setting.class);
    private final Map<Setting, Source> sources = new EnumMap<>(Setting.class);

    private ServerConfig() {
        for (Setting setting : Setting.values()) {
            values.put(setting, setting.fallback());
            sources.put(setting, Source.DEFAULT);
        }
    }

    static ServerConfig load(Optional<Path> directory, Map<String, String> environment, Map<String, String> commandLine) {
        ServerConfig config = new ServerConfig();
        directory.map(path -> path.resolve(FILE)).filter(Files::exists).ifPresent(file -> {
            Properties properties = new Properties();
            try (InputStream in = Files.newInputStream(file)) {
                properties.load(in);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot read " + file, e);
            }
            properties.forEach((key, value) -> config.set(Setting.of(key.toString()), value.toString().strip(), Source.FILE));
        });
        Setting.removedVariables().forEach((variable, message) -> {
            if (environment.containsKey(variable)) {
                throw new IllegalArgumentException(variable + ": " + message);
            }
        });
        commandLine.keySet().forEach(key -> Setting.removed(key).ifPresent(message -> {
            throw new IllegalArgumentException(message);
        }));
        for (Setting setting : Setting.values()) {
            Optional.ofNullable(environment.get(setting.environmentVariable()))
                    .ifPresent(value -> config.set(setting, value, Source.ENVIRONMENT));
        }
        commandLine.forEach((key, value) -> {
            if (isSetting(key)) {
                config.set(Setting.of(key), value, Source.COMMAND_LINE);
            }
        });
        return config;
    }

    static boolean isSetting(String key) {
        try {
            Setting.of(key);
            return true;
        } catch (IllegalArgumentException unknown) {
            return false;
        }
    }

    private void set(Setting setting, String value, Source source) {
        values.put(setting, value);
        sources.put(setting, source);
    }

    String string(Setting setting) {
        return values.get(setting);
    }

    int integer(Setting setting) {
        return Integer.parseInt(values.get(setting));
    }

    long number(Setting setting) {
        return Long.parseLong(values.get(setting));
    }

    long megabytes(Setting setting) {
        long megabytes = number(setting);
        if (megabytes < 1 || megabytes > MAX_MEGABYTES) {
            throw new IllegalArgumentException("%s must be between 1 and %,d, not %d".formatted(setting.key(), MAX_MEGABYTES, megabytes));
        }
        return megabytes << 20;
    }

    int positive(Setting setting) {
        long value = number(setting);
        if (value < 1 || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("%s must be between 1 and %,d, not %d".formatted(setting.key(), Integer.MAX_VALUE, value));
        }
        return (int) value;
    }

    private long checkpointWalBytes() {
        String value = string(Setting.CHECKPOINT_WAL_MB);
        if (value.equalsIgnoreCase("auto")) {
            return EngineOptions.AUTOMATIC_CHECKPOINTS;
        }
        if (!value.matches("-?[0-9]+")) {
            throw new IllegalArgumentException("checkpoint_wal_mb must be auto or a number of megabytes, not " + value);
        }
        return megabytes(Setting.CHECKPOINT_WAL_MB);
    }

    private long historyBytes() {
        String value = string(Setting.HISTORY_MAX_MB);
        if (value.equalsIgnoreCase("auto")) {
            return EngineOptions.AUTOMATIC_HISTORY;
        }
        if (value.equalsIgnoreCase("off")) {
            return EngineOptions.UNLIMITED_HISTORY;
        }
        if (!value.matches("-?[0-9]+")) {
            throw new IllegalArgumentException("history_max_mb must be auto, off or a number of megabytes, not " + value);
        }
        return megabytes(Setting.HISTORY_MAX_MB);
    }

    boolean flag(Setting setting) {
        return switch (values.get(setting).toLowerCase()) {
            case "on", "true", "yes", "1" -> true;
            case "off", "false", "no", "0" -> false;
            default -> throw new IllegalArgumentException(setting.key() + " must be on or off, not " + values.get(setting));
        };
    }

    InetSocketAddress address() {
        return new InetSocketAddress(string(Setting.LISTEN_ADDRESS), integer(Setting.PORT));
    }

    EngineOptions engineOptions() {
        return EngineOptions.defaults()
                .withPageSize(integer(Setting.PAGE_SIZE))
                .withDurability(Durability.valueOf(string(Setting.DURABILITY).toUpperCase()))
                .withWalMode(string(Setting.WAL_MODE).equalsIgnoreCase("images") ? WalMode.PAGE_IMAGES : WalMode.PAGE_REFERENCES)
                .withNodeCacheBytes(megabytes(Setting.NODE_CACHE_MB))
                .withMaxOpenSegmentFiles(positive(Setting.MAX_OPEN_SEGMENT_FILES))
                .withCheckpointWalBytes(checkpointWalBytes())
                .withWriteBufferBytes(megabytes(Setting.WRITE_BUFFER_MB))
                .withHistoryLimit(integer(Setting.HISTORY_LIMIT))
                .withHistoryBytes(historyBytes())
                .withCompactionLiveRatio(Double.parseDouble(string(Setting.COMPACTION_LIVE_RATIO)))
                .withFeedRetention(number(Setting.FEED_RETENTION_GENERATIONS));
    }

    DatabaseOptions databaseOptions() {
        long transactionPages = number(Setting.TRANSACTION_PAGE_BUDGET);
        return DatabaseOptions.defaults()
                .withEngine(engineOptions())
                .withQueryPages(number(Setting.QUERY_PAGE_BUDGET))
                .withTransactionPages(transactionPages <= 0 ? Long.MAX_VALUE : transactionPages)
                .withEncoder(encoder());
    }

    private Encoder encoder() {
        int dimensions = integer(Setting.EMBEDDING_DIMENSIONS);
        Optional<String> key = Optional.of(string(Setting.EMBEDDING_API_KEY)).filter(value -> !value.isBlank());
        return switch (string(Setting.EMBEDDING_PROVIDER).toLowerCase()) {
            case "hashing" -> Encoder.hashing(dimensions);
            case "openai" -> new HttpEncoder(URI.create(required(Setting.EMBEDDING_URL, "embedding_provider openai")),
                    required(Setting.EMBEDDING_MODEL, "embedding_provider openai"), dimensions, key, HttpEncoder.Protocol.OPENAI);
            case "ollama" -> new HttpEncoder(URI.create(required(Setting.EMBEDDING_URL, "embedding_provider ollama")),
                    required(Setting.EMBEDDING_MODEL, "embedding_provider ollama"), dimensions, key, HttpEncoder.Protocol.OLLAMA);
            default -> throw new IllegalArgumentException("embedding_provider must be hashing, openai or ollama");
        };
    }

    Optional<SSLContext> serverTls() {
        if (!flag(Setting.TLS)) {
            return Optional.empty();
        }
        return Optional.of(Tls.server(Path.of(required(Setting.TLS_CERTIFICATE_FILE, "tls")), Path.of(required(Setting.TLS_KEY_FILE, "tls"))));
    }

    Optional<Tls.Client> clientTls(boolean verifyHostname) {
        if (!flag(Setting.TLS)) {
            return Optional.empty();
        }
        SSLContext context = Stream.of(Setting.TLS_CA_FILE, Setting.TLS_CERTIFICATE_FILE)
                .map(this::string)
                .filter(value -> !value.isBlank())
                .findFirst()
                .map(file -> Tls.trusting(Path.of(file)))
                .orElseGet(Tls::system);
        return Optional.of(new Tls.Client(context, verifyHostname));
    }

    private String required(Setting setting, String requiredBy) {
        String value = string(setting);
        if (value.isBlank()) {
            throw new IllegalArgumentException(setting.key() + " is required by " + requiredBy);
        }
        return value;
    }

    String describe() {
        return Stream.of(Setting.values())
                .filter(setting -> sources.get(setting) != Source.DEFAULT)
                .map(setting -> setting.key() + "=" + (setting == Setting.EMBEDDING_API_KEY ? "***" : string(setting))
                        + " (" + sources.get(setting).name().toLowerCase().replace('_', ' ') + ")")
                .collect(Collectors.joining(", "));
    }

    static String template(Map<Setting, String> overrides) {
        StringBuilder out = new StringBuilder("# HStore configuration. Environment variables HSTORE_<SETTING> and --setting flags override these values.\n");
        for (Setting setting : Setting.values()) {
            out.append("\n# ").append(setting.description()).append('\n');
            String value = overrides.getOrDefault(setting, setting.fallback());
            out.append(overrides.containsKey(setting) ? "" : "#").append(setting.key()).append(" = ").append(value).append('\n');
        }
        return out.toString();
    }
}
