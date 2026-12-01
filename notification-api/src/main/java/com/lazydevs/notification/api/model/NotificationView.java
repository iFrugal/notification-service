package com.lazydevs.notification.api.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.NotificationStatus;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Read-only status of one notification (DD-33), returned by
 * {@link com.lazydevs.notification.api.NotificationService#find} and
 * {@link com.lazydevs.notification.api.NotificationService#findByIdempotencyKey}.
 *
 * <p>Built from the audit record joined with the latest delivery event. It
 * never carries recipient addresses or numbers: only {@link #recipientCount}.
 *
 * <p>Lifecycle as seen through the view:
 * <ul>
 *   <li>{@code PROCESSING} - received and claimed, the send is under way;</li>
 *   <li>{@code SENT} - the provider accepted it ({@link #sentAt});</li>
 *   <li>{@link #deliveryStatus} {@code SENT}, {@code DELIVERED}, {@code READ}
 *       (or a bounce) - a provider callback arrived ({@link #providerSentAt},
 *       {@link #deliveredAt}, {@link #readAt}). The status never moves
 *       backwards: a failure event does not replace {@code DELIVERED} or
 *       {@code READ} (DD-39);</li>
 *   <li>{@code FAILED} or {@code REJECTED} - with {@link #failureType},
 *       {@link #errorCode} and {@link #failedAt}; error code
 *       {@code IN_PROGRESS_TIMEOUT} with failure type {@code AMBIGUOUS} for a
 *       send settled by the idempotency in-progress timeout (DD-32).</li>
 * </ul>
 * An idempotent replay creates no record of its own: the view of the key is
 * the view of the request that first used it.
 *
 * @param requestId         request id
 * @param tenantId          tenant id
 * @param callerId          calling service, may be {@code null}
 * @param idempotencyKey    idempotency key, may be {@code null}
 * @param correlationId     correlation id, may be {@code null}
 * @param channel           channel
 * @param notificationType  notification type
 * @param provider          provider that handled the send, {@code null} before dispatch
 * @param templateId        explicit template id of the request, may be {@code null}
 * @param recipientCount    number of recipient addresses, {@code null} when unknown
 * @param metadata          the request's own metadata map, as the caller sent it
 * @param status            send status
 * @param failureType       failure classification, {@code null} unless failed
 * @param errorCode         error code, {@code null} unless failed
 * @param errorMessage      error message after the {@code MessageScrubber}
 * @param providerMessageId provider message id, may be {@code null}
 * @param receivedAt        when the request was received
 * @param sentAt            when the provider accepted it
 * @param deliveredAt       when delivery was confirmed by a provider event
 * @param failedAt          when the send was recorded as failed
 * @param updatedAt         when the record last changed
 * @param deliveryStatus    status of the latest delivery event for the provider
 *                          message id, as text (for example {@code DELIVERED},
 *                          {@code BOUNCED}); {@code null} when none arrived.
 *                          Text, not an enum, so new statuses need no change here.
 * @param deliveryStatusAt  timestamp of that delivery event
 * @param providerSentAt    when the provider first reported the message as
 *                          handed on ({@code SENT} delivery event, the earliest
 *                          one); {@code null} when no such event arrived.
 *                          Distinct from {@link #sentAt}, the time the provider
 *                          accepted the send request (since 1.4.0)
 * @param readAt            when the recipient first read the message (the
 *                          earliest {@code READ} delivery event); {@code null}
 *                          when none arrived (since 1.4.0)
 * @since 1.2.1
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record NotificationView(
        String requestId,
        String tenantId,
        String callerId,
        String idempotencyKey,
        String correlationId,
        Channel channel,
        String notificationType,
        String provider,
        String templateId,
        Integer recipientCount,
        Map<String, String> metadata,
        NotificationStatus status,
        FailureType failureType,
        String errorCode,
        String errorMessage,
        String providerMessageId,
        Instant receivedAt,
        Instant sentAt,
        Instant deliveredAt,
        Instant failedAt,
        Instant updatedAt,
        String deliveryStatus,
        Instant deliveryStatusAt,
        Instant providerSentAt,
        Instant readAt) {

    public NotificationView {
        metadata = metadata == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /**
     * The 1.2.1 to 1.3.x constructor: {@link #providerSentAt} and
     * {@link #readAt} are {@code null}.
     */
    @SuppressWarnings("java:S107") // mirrors the record's components
    public NotificationView(String requestId, String tenantId, String callerId, String idempotencyKey,
                            String correlationId, Channel channel, String notificationType, String provider,
                            String templateId, Integer recipientCount, Map<String, String> metadata,
                            NotificationStatus status, FailureType failureType, String errorCode,
                            String errorMessage, String providerMessageId, Instant receivedAt, Instant sentAt,
                            Instant deliveredAt, Instant failedAt, Instant updatedAt, String deliveryStatus,
                            Instant deliveryStatusAt) {
        this(requestId, tenantId, callerId, idempotencyKey, correlationId, channel, notificationType, provider,
                templateId, recipientCount, metadata, status, failureType, errorCode, errorMessage,
                providerMessageId, receivedAt, sentAt, deliveredAt, failedAt, updatedAt, deliveryStatus,
                deliveryStatusAt, null, null);
    }
}
