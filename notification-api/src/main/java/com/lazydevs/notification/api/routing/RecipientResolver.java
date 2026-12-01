package com.lazydevs.notification.api.routing;

import com.lazydevs.notification.api.Channel;

import java.util.List;

/**
 * Finds who an event notifies on a channel (DD-41). Implemented by the host,
 * which knows its users and their addresses; the library never looks them up.
 *
 * <p>The event's {@link NotificationEvent#tenantId()} tells the host which
 * tenant to resolve in; how it scopes the lookup (a tenant setting on the
 * connection, a filter) is its own business.
 *
 * @since 1.5.0
 */
@FunctionalInterface
public interface RecipientResolver {

    /**
     * @return the recipients, possibly empty; a recipient without an address
     *         for the channel may be returned and is then recorded as skipped
     *         by the built-in {@code reachable} gate
     * @throws RuntimeException when the lookup failed; the whole event is
     *         retried by its source, which is safe because routing is idempotent
     */
    List<ResolvedRecipient> resolve(NotificationEvent event, Channel channel);
}
