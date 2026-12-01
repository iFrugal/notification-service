package com.lazydevs.notification.routing.dispatch;

import com.lazydevs.notification.api.NotificationService;
import com.lazydevs.notification.api.exception.IdempotencyInProgressException;
import com.lazydevs.notification.api.exception.NotificationException;
import com.lazydevs.notification.api.exception.RateLimitExceededException;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.model.NotificationRequest;
import com.lazydevs.notification.api.model.NotificationResponse;
import com.lazydevs.notification.api.push.PushTargeting;
import com.lazydevs.notification.api.routing.DispatchFailure;
import com.lazydevs.notification.api.routing.DispatchRecord;
import com.lazydevs.notification.api.routing.DispatchStore;
import com.lazydevs.notification.api.util.PiiMasking;
import com.lazydevs.notification.routing.LogValues;
import com.lazydevs.notification.routing.RoutingMetrics;
import lazydevs.persistence.connection.multitenant.TenantContext;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.context.SmartLifecycle;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sends due dispatches through the existing {@link NotificationService} send
 * path (DD-43).
 *
 * <p>Every {@code interval} it claims up to {@code batch-size} due dispatches
 * under a lease, and sends them one by one; a full batch is followed at once
 * by the next. Per dispatch:
 * <ul>
 *   <li>past its {@code expiresAt}: {@code EXPIRED}, not sent;</li>
 *   <li>sent (or accepted): {@code SENT} with the provider's message id;</li>
 *   <li>{@code TRANSIENT} or {@code UNKNOWN} failure, rate limit, or another send
 *       of the same key still in progress: retried after the {@link DispatchPolicy}
 *       delay, which honours the response's Retry-After; {@code DEAD} once the
 *       channel's attempts are used up;</li>
 *   <li>{@code PERMANENT} failure: {@code DEAD};</li>
 *   <li>{@code AMBIGUOUS} failure (the provider may have accepted it): {@code DEAD}
 *       with that failure type, never retried blindly; requeueing is an operator's
 *       decision;</li>
 *   <li>a push to a user without devices: {@code SKIPPED} ({@code no-devices}).</li>
 * </ul>
 *
 * <p>The claim's lease is renewed for each record right before it is sent, and a record this
 * dispatcher no longer holds is skipped. Each send carries the idempotency key {@code eventId:channel:recipientKey}
 * (its SHA-256 when longer than 255 characters), so with an idempotency store
 * configured a dispatch whose lease ran out mid-send is not sent twice. Several
 * replicas may run dispatchers: claims never overlap, and an outcome is
 * written only while the dispatcher still holds the lease.
 */
@Slf4j
public class Dispatcher implements SmartLifecycle {

    /** Outcome tag: sent. */
    public static final String SENT = "sent";
    /** Outcome tag: will be retried. */
    public static final String RETRY = "retry";
    /** Outcome tag: dead. */
    public static final String DEAD = "dead";
    /** Outcome tag: expired before it was sent. */
    public static final String EXPIRED = "expired";
    /** Outcome tag: skipped at send time. */
    public static final String SKIPPED = "skipped";
    /** Outcome tag: the lease ran out before the outcome was written. */
    public static final String LEASE_LOST = "lease_lost";

    /**
     * Error code of a dispatch made dead because the idempotency store would never let a retry resend:
     * the failure of an earlier attempt is replayed, or its key is still held.
     */
    public static final String IDEMPOTENCY_POLICY_BLOCKS_RETRY = "IDEMPOTENCY_POLICY_BLOCKS_RETRY";

    /** Longest idempotency key the send path accepts. */
    static final int MAX_IDEMPOTENCY_KEY = 255;

    private final DispatchStore store;
    private final NotificationService notifications;
    private final DispatchPolicy policy;
    private final DispatcherSettings settings;
    private final RoutingMetrics metrics;
    private final Clock clock;
    private ScheduledExecutorService executor;
    private volatile boolean running;

    public Dispatcher(DispatchStore store, NotificationService notifications, DispatchPolicy policy,
                      DispatcherSettings settings, RoutingMetrics metrics, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.notifications = Objects.requireNonNull(notifications, "notifications");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.metrics = metrics == null ? RoutingMetrics.NOOP : metrics;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Claim one batch of due dispatches and send them.
     *
     * @return how many were claimed
     */
    public int dispatchDue() {
        List<DispatchRecord> claimed = store.claimDue(settings.batchSize(), settings.lease(), settings.owner());
        for (DispatchRecord record : claimed) {
            dispatch(record);
        }
        return claimed.size();
    }

    /** Send one claimed dispatch and record its outcome. */
    void dispatch(DispatchRecord record) {
        try (MDC.MDCCloseable _ = MDC.putCloseable("eventId", record.eventId());
             MDC.MDCCloseable _ = MDC.putCloseable("dispatchId", record.id());
             MDC.MDCCloseable _ = MDC.putCloseable("tenantId", record.tenantId());
             MDC.MDCCloseable _ = MDC.putCloseable("channel", record.channel().name())) {
            // One lease covers the whole batch; renew this record's lease right before its send, so a record
            // another dispatcher claimed while earlier ones were being sent is not sent here as well.
            if (!store.renewLease(record.id(), settings.owner(), settings.lease())) {
                metrics.dispatch(record.channel(), LEASE_LOST);
                log.warn("Dispatch skipped, its lease ran out and another dispatcher holds it: dispatchId={}",
                        record.id());
                return;
            }
            Instant now = clock.instant();
            if (record.expiresAt() != null && !now.isBefore(record.expiresAt())) {
                finish(record, EXPIRED, store.markExpired(record.id(), settings.owner()));
                log.info("Dispatch expired unsent: dispatchId={}, eventId={}, channel={}, expiresAt={}",
                        record.id(), LogValues.safe(record.eventId()), record.channel(), record.expiresAt());
                return;
            }
            Attempt attempt = send(record);
            apply(record, attempt);
        }
    }

    private Attempt send(DispatchRecord record) {
        if (record.recipient() == null) {
            return Attempt.dead(new DispatchFailure(FailureType.PERMANENT, "RECIPIENT_UNREADABLE",
                    "The stored recipient could not be read"));
        }
        if (record.tenantId() != null) {
            TenantContext.setTenantId(record.tenantId());
        }
        try {
            return classify(notifications.send(request(record)));
        } catch (RateLimitExceededException e) {
            return Attempt.retry(failure(FailureType.TRANSIENT, e), e.getRetryAfter());
        } catch (IdempotencyInProgressException e) {
            if (record.attempts() > 1) {
                return Attempt.dead(heldKey(record));
            }
            return Attempt.retry(failure(FailureType.TRANSIENT, e), null);
        } catch (NotificationException e) {
            // Template, configuration, provider resolution, key reuse: sending again cannot help.
            return Attempt.dead(failure(FailureType.PERMANENT, e));
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) { // NOSONAR - an Error of one send (NoClassDefFoundError) fails that send only
            log.warn("Dispatch send threw: dispatchId={}, error={}", record.id(), e.getClass().getSimpleName());
            return Attempt.retry(new DispatchFailure(FailureType.UNKNOWN, e.getClass().getSimpleName(),
                    PiiMasking.redact(e.getMessage())), null);
        } finally {
            TenantContext.reset();
        }
    }

    NotificationRequest request(DispatchRecord record) {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("eventId", record.eventId());
        metadata.put("dispatchId", record.id());
        if (record.locale() != null) {
            metadata.put("locale", record.locale());
        }
        return NotificationRequest.builder()
                .tenantId(record.tenantId())
                .callerId(settings.callerId())
                .idempotencyKey(idempotencyKey(record))
                .correlationId(record.eventId())
                .notificationType(record.eventType())
                .channel(record.channel())
                .recipient(record.recipient())
                .templateId(record.templateId())
                .templateData(new LinkedHashMap<>(record.model()))
                .metadata(metadata)
                .build();
    }

    /** {@link DispatchRecord#dispatchKey()}, or {@code sha256:<hex>} of it when it is too long for the send path. */
    static String idempotencyKey(DispatchRecord record) {
        String key = record.dispatchKey();
        if (key.length() <= MAX_IDEMPOTENCY_KEY) {
            return key;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * A retry found its key still held. Either an earlier attempt of this dispatch failed and the idempotency
     * failure policy kept the key ({@code KEEP}), or an earlier attempt never finished; either way waiting
     * cannot resend. The failure type is the last recorded attempt's, or {@code AMBIGUOUS} when the earlier
     * attempt left no outcome (it may have been delivered).
     */
    private static DispatchFailure heldKey(DispatchRecord record) {
        FailureType type = record.lastFailureType() != null ? record.lastFailureType() : FailureType.AMBIGUOUS;
        return new DispatchFailure(type, IDEMPOTENCY_POLICY_BLOCKS_RETRY,
                "The idempotency key of an earlier attempt is still held (notification.idempotency.failure-policy"
                        + " KEEP, or an attempt that never finished); a retry cannot resend. Requeue once the key"
                        + " is released or expired.");
    }

    static Attempt classify(NotificationResponse response) {
        if (response == null) {
            return Attempt.retry(new DispatchFailure(FailureType.UNKNOWN, "NULL_RESPONSE",
                    "The send path returned no response"), null);
        }
        boolean failed = response.status() == com.lazydevs.notification.api.NotificationStatus.FAILED
                || response.status() == com.lazydevs.notification.api.NotificationStatus.REJECTED;
        if (failed && Boolean.TRUE.equals(response.idempotentReplay())) {
            // The idempotency store answered with an earlier attempt's failure instead of sending: it keeps
            // the key (failure-policy RELEASE_TRANSIENT for a non-transient failure), so every retry would get
            // the same answer until the key expires.
            FailureType kept = response.failureType() != null ? response.failureType() : FailureType.UNKNOWN;
            return Attempt.dead(new DispatchFailure(kept, IDEMPOTENCY_POLICY_BLOCKS_RETRY,
                    "The idempotency store replayed an earlier failure (" + response.errorCode()
                            + ") instead of sending; notification.idempotency.failure-policy keeps this key."
                            + " Requeue once the key is released or expired."));
        }
        switch (response.status()) {
            case SENT, DELIVERED, ACCEPTED, PROCESSING -> {
                return Attempt.sent(response.providerMessageId());
            }
            default -> {
                // FAILED, REJECTED
            }
        }
        if (PushTargeting.NO_DEVICES.equals(response.errorCode())) {
            return Attempt.skipped("no-devices: " + PushTargeting.NO_DEVICES);
        }
        FailureType type = response.failureType();
        if (type == null) {
            type = response.status() == com.lazydevs.notification.api.NotificationStatus.REJECTED
                    ? FailureType.PERMANENT : FailureType.UNKNOWN;
        }
        DispatchFailure failure = new DispatchFailure(type, response.errorCode(),
                PiiMasking.redact(response.errorMessage()));
        return switch (type) {
            case TRANSIENT, UNKNOWN -> Attempt.retry(failure, response.retryAfter());
            case PERMANENT, AMBIGUOUS -> Attempt.dead(failure);
        };
    }

    private void apply(DispatchRecord record, Attempt attempt) {
        String owner = settings.owner();
        switch (attempt.kind()) {
            case SENT -> {
                finish(record, SENT, store.markSent(record.id(), owner, attempt.providerMessageId()));
                log.info("Dispatch sent: dispatchId={}, eventId={}, channel={}, attempts={}",
                        record.id(), LogValues.safe(record.eventId()), record.channel(), record.attempts());
            }
            case SKIPPED -> {
                finish(record, SKIPPED, store.markSkipped(record.id(), owner, attempt.reason()));
                log.info("Dispatch skipped at send time: dispatchId={}, eventId={}, channel={}, reason={}",
                        record.id(), LogValues.safe(record.eventId()), record.channel(), attempt.reason());
            }
            case DEAD -> markDead(record, attempt.failure());
            case RETRY -> {
                int maxAttempts = policy.maxAttempts(record.channel());
                if (record.attempts() >= maxAttempts) {
                    markDead(record, attempt.failure());
                    return;
                }
                Instant next = clock.instant().plus(policy.retryDelay(record.attempts(), attempt.retryAfter()));
                finish(record, RETRY, store.markRetry(record.id(), owner, next, attempt.failure()));
                log.info("Dispatch will be retried: dispatchId={}, eventId={}, channel={}, attempt={}/{}, next={},"
                                + " failureType={}, error={}", record.id(), LogValues.safe(record.eventId()),
                        record.channel(), record.attempts(), maxAttempts, next, attempt.failure().failureType(),
                        LogValues.safe(attempt.failure().errorCode()));
            }
        }
    }

    private void markDead(DispatchRecord record, DispatchFailure failure) {
        finish(record, DEAD, store.markDead(record.id(), settings.owner(), failure));
        log.warn("Dispatch dead: dispatchId={}, eventId={}, channel={}, attempts={}, failureType={}, error={}",
                record.id(), LogValues.safe(record.eventId()), record.channel(), record.attempts(),
                failure.failureType(), LogValues.safe(failure.describe()));
    }

    private void finish(DispatchRecord record, String outcome, boolean written) {
        if (written) {
            metrics.dispatch(record.channel(), outcome);
        } else {
            metrics.dispatch(record.channel(), LEASE_LOST);
            log.warn("Dispatch outcome not written, the lease was lost: dispatchId={}, outcome={}",
                    record.id(), outcome);
        }
    }

    private static DispatchFailure failure(FailureType type, NotificationException e) {
        return new DispatchFailure(type, e.getErrorCode(), PiiMasking.redact(e.getMessage()));
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        running = true;
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "notification-dispatcher");
            thread.setDaemon(true);
            return thread;
        });
        long millis = settings.interval().toMillis();
        executor.scheduleWithFixedDelay(this::poll, millis, millis, TimeUnit.MILLISECONDS);
        log.info("Notification dispatcher started: owner={}, interval={}, batchSize={}, lease={}",
                settings.owner(), settings.interval(), settings.batchSize(), settings.lease());
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException _) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }

    private void poll() {
        // An exception escaping a scheduled task cancels every later run.
        try {
            int claimed;
            do {
                claimed = dispatchDue();
            } while (running && claimed >= settings.batchSize());
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) { // NOSONAR - an escaping Error would cancel every later poll
            log.warn("Dispatch poll failed; claimed dispatches are retried when their lease runs out: {}",
                    PiiMasking.redact(e.toString()));
        }
    }

    /** What one send attempt came to. */
    record Attempt(Kind kind, String providerMessageId, DispatchFailure failure, Duration retryAfter, String reason) {

        enum Kind { SENT, RETRY, DEAD, SKIPPED }

        static Attempt sent(String providerMessageId) {
            return new Attempt(Kind.SENT, providerMessageId, null, null, null);
        }

        static Attempt retry(DispatchFailure failure, Duration retryAfter) {
            return new Attempt(Kind.RETRY, null, failure, retryAfter, null);
        }

        static Attempt dead(DispatchFailure failure) {
            return new Attempt(Kind.DEAD, null, failure, null, null);
        }

        static Attempt skipped(String reason) {
            return new Attempt(Kind.SKIPPED, null, null, null, reason);
        }
    }
}
