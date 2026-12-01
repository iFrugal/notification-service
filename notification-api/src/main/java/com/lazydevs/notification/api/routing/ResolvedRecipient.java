package com.lazydevs.notification.api.routing;

import com.lazydevs.notification.api.model.Recipient;

import java.util.Map;
import java.util.Objects;

/**
 * One recipient of an event on one channel, as found by a
 * {@link RecipientResolver} (DD-41).
 *
 * @param recipientKey stable identity of the person or thing notified, for
 *                     example a user id; with the event id and the channel it
 *                     makes the dispatch unique. Never blank.
 * @param recipient    the channel address in the library's own model; its
 *                     {@link Recipient#channelType()} must match the channel
 * @param locale       locale tag for the message, or {@code null}
 * @param model        template model additions, merged over the event payload;
 *                     never {@code null}
 * @since 1.5.0
 */
public record ResolvedRecipient(
        String recipientKey,
        Recipient recipient,
        String locale,
        Map<String, Object> model) {

    public ResolvedRecipient {
        RoutingValues.requireText(recipientKey, "recipientKey");
        Objects.requireNonNull(recipient, "recipient");
        model = RoutingValues.copy(model);
    }

    /** A recipient without locale or model additions. */
    public static ResolvedRecipient of(String recipientKey, Recipient recipient) {
        return new ResolvedRecipient(recipientKey, recipient, null, Map.of());
    }
}
