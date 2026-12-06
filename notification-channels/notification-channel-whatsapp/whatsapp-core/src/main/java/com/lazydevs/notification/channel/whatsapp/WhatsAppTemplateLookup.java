package com.lazydevs.notification.channel.whatsapp;

import java.util.Objects;

/**
 * The outcome of reading one template definition from the provider (DD-45). A lookup never
 * throws: every failure is one of these outcomes, with a message for an editor.
 *
 * @param outcome    what happened
 * @param definition the definition when {@link Outcome#FOUND}, otherwise {@code null}
 * @param message    why there is no definition, for display; {@code null} when found. Never
 *                   contains a credential
 * @since 1.7.0
 */
public record WhatsAppTemplateLookup(Outcome outcome, WhatsAppTemplateDefinition definition, String message) {

    /** What a lookup found. */
    public enum Outcome {
        /** The provider has the template in this language. */
        FOUND,
        /** The provider answered and has no template of this name and language. */
        NOT_FOUND,
        /** The provider could not be asked or did not answer usefully: network, credentials, HTTP error. */
        UNAVAILABLE,
        /** No provider account is configured for the tenant, so nothing was asked. */
        NOT_CONNECTED
    }

    /**
     * Checks that a definition comes with {@link Outcome#FOUND} and only then.
     *
     * @throws IllegalArgumentException when the definition does not match the outcome
     */
    public WhatsAppTemplateLookup {
        Objects.requireNonNull(outcome, "outcome");
        if ((outcome == Outcome.FOUND) != (definition != null)) {
            throw new IllegalArgumentException("a definition comes with FOUND and only with FOUND");
        }
    }

    /**
     * @param definition the definition
     * @return a {@link Outcome#FOUND} lookup
     */
    public static WhatsAppTemplateLookup found(WhatsAppTemplateDefinition definition) {
        return new WhatsAppTemplateLookup(Outcome.FOUND, Objects.requireNonNull(definition, "definition"), null);
    }

    /**
     * @param message what was looked for
     * @return a {@link Outcome#NOT_FOUND} lookup
     */
    public static WhatsAppTemplateLookup notFound(String message) {
        return new WhatsAppTemplateLookup(Outcome.NOT_FOUND, null, message);
    }

    /**
     * @param message what failed, without credentials
     * @return an {@link Outcome#UNAVAILABLE} lookup
     */
    public static WhatsAppTemplateLookup unavailable(String message) {
        return new WhatsAppTemplateLookup(Outcome.UNAVAILABLE, null, message);
    }

    /**
     * @param message what is missing from the configuration
     * @return a {@link Outcome#NOT_CONNECTED} lookup
     */
    public static WhatsAppTemplateLookup notConnected(String message) {
        return new WhatsAppTemplateLookup(Outcome.NOT_CONNECTED, null, message);
    }

    /** @return whether a definition was found */
    public boolean isFound() {
        return outcome == Outcome.FOUND;
    }
}
