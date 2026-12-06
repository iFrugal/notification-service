package com.lazydevs.notification.channel.whatsapp;

import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.boot.context.properties.bind.BindableRuntimeHintsRegistrar;

/**
 * GraalVM hints for a native image: binding {@link WhatsAppProperties}, and serialising the
 * {@link WhatsAppTemplatePreview} that a template admin preview returns as its untyped
 * {@code payload}, which Spring cannot infer from the controller signature.
 */
public class WhatsAppRuntimeHints implements RuntimeHintsRegistrar {

    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        BindableRuntimeHintsRegistrar.forTypes(WhatsAppProperties.class).registerHints(hints, classLoader);
        new BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(),
                WhatsAppTemplatePreview.class);
    }
}
