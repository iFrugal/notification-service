package com.lazydevs.notification.api.delivery;

import java.io.Serial;

/**
 * A {@link DeliveryEventStore} could not record an event, thrown by
 * {@link DeliveryEventStore#addOrThrow(DeliveryEvent)} (DD-39).
 *
 * <p>Unchecked. The message names the store and the kind of failure, never
 * the event's attributes; the cause is the backend's exception.
 *
 * @since 1.4.0
 */
public class DeliveryEventStoreException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    public DeliveryEventStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
