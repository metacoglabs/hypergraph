// SPDX-FileCopyrightText: MetaCognition India Pvt Limited
// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0

package io.hstore.server;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

enum Setting {
    LISTEN_ADDRESS("listen_address", "127.0.0.1", "interface the TCP server binds; use 0.0.0.0 inside containers"),
    PORT("port", "7432", "TCP port of the HQL wire protocol"),
    MAX_CONNECTIONS("max_connections", "200", "concurrent client connections before new ones are refused"),
    AUTHENTICATION("authentication", "auto", "auto requires credentials once a user exists; on always; off never"),
    IDLE_TIMEOUT_SECONDS("idle_timeout_seconds", "0", "close connections idle for this long; 0 disables"),
    AUTHENTICATION_TIMEOUT_SECONDS("authentication_timeout_seconds", "30", "close connections that have not authenticated after this long; 0 disables"),
    AUTHENTICATION_FAILURE_DELAY_MS("authentication_failure_delay_ms", "500", "pause before a failed sign-in is answered, from 0 to 10000"),
    MAX_MESSAGE_MB("max_message_mb", "64", "largest request a client may send; clients that have not authenticated are limited to 64 KiB"),
    TLS("tls", "off", "encrypt the wire protocol and Studio with TLS"),
    TLS_CERTIFICATE_FILE("tls_certificate_file", "", "PEM certificate chain the server presents when tls is on"),
    TLS_KEY_FILE("tls_key_file", "", "unencrypted PKCS#8 PEM private key for tls_certificate_file"),
    TLS_CA_FILE("tls_ca_file", "", "PEM certificates that connect and ping trust; defaults to tls_certificate_file, then the system store"),
    STUDIO("studio", "on", "serve the HStore Studio web console over HTTP"),
    STUDIO_PORT("studio_port", "7480", "HTTP port of HStore Studio"),
    STUDIO_SESSION_MINUTES("studio_session_minutes", "60", "idle minutes before a studio session is closed"),
    STUDIO_ASSETS("studio_assets", "", "serve Studio files from this directory instead of the binary; for Studio development"),
    PAGE_SIZE("page_size", "16384", "page size in bytes, fixed when the data directory is initialised"),
    DURABILITY("durability", "sync", "sync waits for fsync before acknowledging commits; async does not"),
    WAL_MODE("wal_mode", "references", "references logs page checksums and syncs data first; images logs full page images"),
    NODE_CACHE_MB("node_cache_mb", "256", "megabytes of heap for decoded tree nodes, each counted at an estimate of its size"),
    MAX_OPEN_SEGMENT_FILES("max_open_segment_files", "256", "segment files kept open at once; opening another closes the least recently used"),
    CHECKPOINT_WAL_MB("checkpoint_wal_mb", "auto", "megabytes of write-ahead log that trigger a background checkpoint; auto sizes it from the store"),
    WRITE_BUFFER_MB("write_buffer_mb", "64", "megabytes of committed tree nodes kept in memory until a checkpoint writes them"),
    HISTORY_LIMIT("history_limit", "64", "committed generations retained for time travel"),
    HISTORY_MAX_MB("history_max_mb", "auto", "megabytes of replaced pages history may keep on disk; auto is half the live data, at least 64; off removes the limit"),
    COMPACTION_LIVE_RATIO("compaction_live_ratio", "0.5", "sealed segments whose live node images fall below this ratio are compacted"),
    FEED_RETENTION_GENERATIONS("feed_retention_generations", "100000", "change-feed generations kept for HISTORY and subscribers"),
    QUERY_PAGE_BUDGET("query_page_budget", "2000000", "page visits one query may perform before it is aborted"),
    TRANSACTION_PAGE_BUDGET("transaction_page_budget", "0", "pages one transaction may write; 0 is unlimited"),
    EMBEDDING_PROVIDER("embedding_provider", "hashing", "hashing (built in), openai or ollama"),
    EMBEDDING_URL("embedding_url", "", "endpoint of an external embedding service"),
    EMBEDDING_MODEL("embedding_model", "", "model name sent to the embedding service"),
    EMBEDDING_DIMENSIONS("embedding_dimensions", "256", "vector dimensions produced by the encoder"),
    EMBEDDING_API_KEY("embedding_api_key", "", "bearer token for the embedding service"),
    LOG_LEVEL("log_level", "info", "debug, info, warning or error"),
    LOG_STATEMENT("log_statement", "none", "none, ddl, mod or all statements are logged"),
    LOG_MIN_DURATION_MS("log_min_duration_ms", "-1", "log statements slower than this many milliseconds; -1 disables"),
    LOG_CONNECTIONS("log_connections", "on", "log connection, authentication and disconnection events"),
    LOG_DIRECTORY("log_directory", "", "directory for rotating log files in addition to stderr; empty disables"),
    LOG_ROTATION_MB("log_rotation_mb", "64", "size of one log file before rotation"),
    LOG_FILE_COUNT("log_file_count", "8", "number of rotated log files kept");

    private static final Map<String, String> REMOVED = Map.of(
            "cache_nodes", "cache_nodes is no longer supported: the node cache is now sized in megabytes. Remove cache_nodes and set node_cache_mb instead",
            "cache_mb", "cache_mb is now called node_cache_mb, since it only sizes the decoded nodes kept on the heap. Rename it to node_cache_mb");

    private final String key;
    private final String fallback;
    private final String description;

    Setting(String key, String fallback, String description) {
        this.key = key;
        this.fallback = fallback;
        this.description = description;
    }

    String key() {
        return key;
    }

    String fallback() {
        return fallback;
    }

    String description() {
        return description;
    }

    String environmentVariable() {
        return "HSTORE_" + key.toUpperCase();
    }

    static Optional<String> removed(String key) {
        return Optional.ofNullable(REMOVED.get(normalize(key)));
    }

    static Map<String, String> removedVariables() {
        return REMOVED.entrySet().stream().collect(Collectors.toMap(entry -> "HSTORE_" + entry.getKey().toUpperCase(), Map.Entry::getValue));
    }

    private static String normalize(String key) {
        return key.toLowerCase().replace('-', '_');
    }

    static Setting of(String key) {
        String normalized = normalize(key);
        removed(normalized).ifPresent(message -> {
            throw new IllegalArgumentException(message);
        });
        for (Setting setting : values()) {
            if (setting.key.equals(normalized)) {
                return setting;
            }
        }
        throw new IllegalArgumentException("unknown setting '" + key + "'");
    }
}
