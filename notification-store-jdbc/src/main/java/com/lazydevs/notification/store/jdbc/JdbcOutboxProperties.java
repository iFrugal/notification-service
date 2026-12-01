package com.lazydevs.notification.store.jdbc;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * The JDBC outbox event source (DD-42), bound under
 * {@code notification.routing.source.jdbc-outbox.*}. Used only with
 * {@code notification.routing.enabled=true} and {@code enabled=true} here.
 *
 * <pre>
 * notification:
 *   routing:
 *     source:
 *       jdbc-outbox:
 *         enabled: true
 *         table: app.outbox
 *         columns:
 *           type: event_type
 *           key: aggregate_id
 *           tenant: ""            # the table has no tenant column
 *         consumer: notifications
 * </pre>
 *
 * @since 1.5.0
 */
@Data
@ConfigurationProperties(prefix = "notification.routing.source.jdbc-outbox")
public class JdbcOutboxProperties {

    /** Read events from the host's outbox table. */
    private boolean enabled = false;

    /** The outbox table, optionally schema-qualified. Required. */
    private String table;

    /** Column names of the outbox table. */
    private Columns columns = new Columns();

    /** This consumer's name; its cursor and processed set are kept under it. */
    private String consumer = "notifications";

    /** This replica's name on the consumer's lease. Blank: host name plus a random suffix. */
    private String owner;

    /** Delay between polls when the last one found less than a full batch. */
    private Duration pollInterval = Duration.ofSeconds(1);

    /** Most events read per poll. */
    private int batchSize = 100;

    /** How long the active replica keeps the consumer; renewed with every handled event. */
    private Duration lease = Duration.ofSeconds(30);

    /** Delay before a failed event is read again, doubled per attempt. */
    private Duration retryBackoff = Duration.ofSeconds(5);

    /** Longest delay between attempts of a failed event. */
    private Duration maxRetryBackoff = Duration.ofMinutes(5);

    /** Attempts before a failing event is given up, logged at ERROR and marked processed; 0 retries for ever. */
    private int maxAttempts = 0;

    /** Event id = prefix + row id. Unset: the table name and a colon, for example {@code app.outbox:42}. */
    private String eventIdPrefix;

    /** Where a consumer without a cursor starts: {@code latest} (rows written from now on) or {@code earliest}. */
    private JdbcOutboxSettings.StartFrom startFrom = JdbcOutboxSettings.StartFrom.LATEST;

    /** How long an observation of the outbox ages before the watermark may pass it. */
    private Duration watermarkDelay = Duration.ofSeconds(10);

    /**
     * An {@code xid8} column of the outbox with {@code DEFAULT pg_current_xact_id()}. Strongly
     * recommended when ids are not taken by the very INSERT that writes them (ORM pre-allocation,
     * sequence CACHE greater than 1, a separate SELECT nextval): without it such rows can be skipped
     * for good. When set, the watermark follows each row's writing transaction instead of its id. Use a
     * new consumer name when switching an existing consumer to it.
     */
    private String horizonColumn;

    /** Name of the DataSource bean of the outbox's database. Blank: the store's, else the application's. */
    private String datasourceBeanName;

    /** Column names. Blank {@code key} or {@code tenant} means the table has no such column. */
    @Data
    public static class Columns {

        /**
         * {@code bigint} id from a sequence. Without horizon-column, it must be taken by the INSERT that
         * writes the row (DEFAULT nextval, sequence CACHE 1), or rows can be skipped.
         */
        private String id = "id";

        /** Event type. */
        private String type = "event_type";

        /** Entity key. */
        private String key = "event_key";

        /** Tenant id. */
        private String tenant = "tenant_id";

        /** JSON object payload. */
        private String payload = "payload";

        /** Time the row was written. */
        private String createdAt = "created_at";
    }
}
