package com.lazydevs.notification.store.jdbc;

import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Settings of a {@link JdbcOutboxEventSource} (DD-42). Table and column names
 * are interpolated into SQL, so they must be plain identifiers (the table may
 * be schema-qualified); anything else is refused at startup.
 *
 * @param table           the host's outbox table, optionally {@code schema.table}
 * @param idColumn        {@code bigint} id from a sequence; commits may be out of order. Without
 *                        {@code horizonColumn} each id must be taken by the {@code INSERT} that writes it
 *                        ({@code DEFAULT nextval}, sequence {@code CACHE 1}); ids taken earlier (ORM
 *                        pre-allocation, a separate {@code SELECT nextval}, a cached sequence) can be
 *                        written after the watermark passed them and are then never read
 * @param typeColumn      the event type
 * @param keyColumn       the entity key, or {@code null} when the table has none
 * @param tenantColumn    the tenant, or {@code null} when the table has none
 * @param payloadColumn   the payload, a JSON object ({@code jsonb}, {@code json} or text)
 * @param createdAtColumn when the row was written; becomes the event's {@code occurredAt}
 * @param consumer        this consumer's name: its cursor and processed set
 * @param owner           this replica's name on the lease
 * @param pollInterval    delay between polls when the last one found less than a full batch
 * @param batchSize       most events read per poll
 * @param lease           how long the active replica keeps the consumer without polling
 * @param retryBackoff    delay before a failed event is read again, doubled per attempt
 * @param maxRetryBackoff longest delay between attempts of a failed event
 * @param maxAttempts     attempts before a failing event is given up (logged and marked
 *                        processed); 0 retries for ever
 * @param eventIdPrefix   event id = prefix + row id, so ids are unique across sources
 * @param startFrom       where a new consumer starts
 * @param watermarkDelay  how long an observation ages before the watermark may pass it (without
 *                        {@code horizonColumn})
 * @param horizonColumn   an {@code xid8} column with {@code DEFAULT pg_current_xact_id()}, or {@code null}.
 *                        When set, the watermark follows the writing transaction of each row instead of
 *                        its id, so ids may be taken in any way and at any time
 */
public record JdbcOutboxSettings(
        String table,
        String idColumn,
        String typeColumn,
        String keyColumn,
        String tenantColumn,
        String payloadColumn,
        String createdAtColumn,
        String consumer,
        String owner,
        Duration pollInterval,
        int batchSize,
        Duration lease,
        Duration retryBackoff,
        Duration maxRetryBackoff,
        int maxAttempts,
        String eventIdPrefix,
        StartFrom startFrom,
        Duration watermarkDelay,
        String horizonColumn) {

    /** Where a consumer without a cursor row starts. */
    public enum StartFrom {
        /** After the newest row at the first start: earlier rows are never routed. */
        LATEST,
        /** At the first row of the table. */
        EARLIEST
    }

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern TABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?");
    private static final String PREFIX = "notification.routing.source.jdbc-outbox.";

    public JdbcOutboxSettings {
        if (table == null || !TABLE.matcher(table.trim()).matches()) {
            throw new IllegalArgumentException(PREFIX + "table must be a plain, optionally schema-qualified,"
                    + " SQL identifier, got '" + table + "'");
        }
        table = table.trim();
        idColumn = column(idColumn, "id-column", false);
        typeColumn = column(typeColumn, "type-column", false);
        keyColumn = column(keyColumn, "key-column", true);
        tenantColumn = column(tenantColumn, "tenant-column", true);
        payloadColumn = column(payloadColumn, "payload-column", false);
        createdAtColumn = column(createdAtColumn, "created-at-column", false);
        horizonColumn = column(horizonColumn, "horizon-column", true);
        if (consumer == null || consumer.isBlank()) {
            throw new IllegalArgumentException(PREFIX + "consumer must not be blank");
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException(PREFIX + "owner must not be blank");
        }
        positive(pollInterval, "poll-interval");
        positive(lease, "lease");
        positive(retryBackoff, "retry-backoff");
        positive(maxRetryBackoff, "max-retry-backoff");
        Objects.requireNonNull(watermarkDelay, PREFIX + "watermark-delay");
        if (watermarkDelay.isNegative()) {
            throw new IllegalArgumentException(PREFIX + "watermark-delay must not be negative");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException(PREFIX + "batch-size must be at least 1, got " + batchSize);
        }
        if (maxAttempts < 0) {
            throw new IllegalArgumentException(PREFIX + "max-attempts must be at least 0, got " + maxAttempts);
        }
        eventIdPrefix = eventIdPrefix == null ? table + ":" : eventIdPrefix;
        startFrom = startFrom == null ? StartFrom.LATEST : startFrom;
    }

    private static String column(String name, String property, boolean optional) {
        if (name == null || name.isBlank()) {
            if (optional) {
                return null;
            }
            throw new IllegalArgumentException(PREFIX + property + " must not be blank");
        }
        String trimmed = name.trim();
        if (!IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(PREFIX + property + " must be a plain SQL identifier, got '"
                    + name + "'");
        }
        return trimmed;
    }

    private static void positive(Duration value, String property) {
        Objects.requireNonNull(value, PREFIX + property);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(PREFIX + property + " must be a positive duration, got " + value);
        }
    }
}
