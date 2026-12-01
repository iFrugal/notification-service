package com.lazydevs.notification.api.routing;

import com.lazydevs.notification.api.Channel;
import com.lazydevs.notification.api.model.FailureType;
import com.lazydevs.notification.api.model.Recipient;
import lombok.Builder;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * One routing decision and, for a live one, its delivery: one event, one
 * channel, one recipient (DD-43). Unique per {@code (eventId, channel,
 * recipientKey)}; a store never overwrites an existing record when the same
 * decision is recorded again.
 *
 * @param id                unique id of the dispatch
 * @param tenantId          the event's tenant, or {@code null}
 * @param eventId           the event's id
 * @param eventType         the event's type
 * @param channel           the channel
 * @param recipientKey      the recipient's stable key
 * @param recipient         the channel address; stored as JSON
 * @param templateId        the template to render
 * @param model             the template model: event payload with the resolver's additions; stored as JSON
 * @param locale            the recipient's locale tag, or {@code null}
 * @param status            the state
 * @param skipReason        for {@link DispatchStatus#SKIPPED}: {@code gate-id: reason}
 * @param attempts          send attempts started
 * @param nextAttemptAt     when a {@link DispatchStatus#PENDING} dispatch is next due
 * @param lastFailureType   classification of the last failed attempt, or {@code null}
 * @param lastError         redacted error of the last failed attempt, or {@code null}
 * @param providerMessageId the provider's id of the sent message, or {@code null}
 * @param occurredAt        when the event happened
 * @param expiresAt         {@code occurredAt + maxAge}: not sent after this; {@code null} for never
 * @param createdAt         when the decision was recorded
 * @param updatedAt         when the record last changed
 * @since 1.5.0
 */
@Builder(toBuilder = true)
@SuppressWarnings("java:S107") // one component per column
public record DispatchRecord(
        String id,
        String tenantId,
        String eventId,
        String eventType,
        Channel channel,
        String recipientKey,
        Recipient recipient,
        String templateId,
        Map<String, Object> model,
        String locale,
        DispatchStatus status,
        String skipReason,
        int attempts,
        Instant nextAttemptAt,
        FailureType lastFailureType,
        String lastError,
        String providerMessageId,
        Instant occurredAt,
        Instant expiresAt,
        Instant createdAt,
        Instant updatedAt) {

    public DispatchRecord {
        RoutingValues.requireText(id, "dispatch id");
        RoutingValues.requireText(eventId, "eventId");
        RoutingValues.requireText(eventType, "eventType");
        Objects.requireNonNull(channel, "channel");
        RoutingValues.requireText(recipientKey, "recipientKey");
        Objects.requireNonNull(status, "status");
        model = RoutingValues.copy(model);
    }

    /**
     * The idempotency key the dispatcher sends under:
     * {@code eventId:channel:recipientKey}. The same decision always gets the
     * same key, so a send repeated after a lost lease is not sent twice.
     */
    public String dispatchKey() {
        return eventId + ":" + channel.name() + ":" + recipientKey;
    }
}
