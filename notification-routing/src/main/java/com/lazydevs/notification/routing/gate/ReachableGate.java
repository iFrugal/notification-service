package com.lazydevs.notification.routing.gate;

import com.lazydevs.notification.api.model.EmailRecipient;
import com.lazydevs.notification.api.model.PushRecipient;
import com.lazydevs.notification.api.model.Recipient;
import com.lazydevs.notification.api.model.SmsRecipient;
import com.lazydevs.notification.api.model.WhatsAppRecipient;
import com.lazydevs.notification.api.routing.ChannelGate;
import com.lazydevs.notification.api.routing.GateContext;
import com.lazydevs.notification.api.routing.GateKind;
import com.lazydevs.notification.api.routing.GateResult;

import java.util.List;

/**
 * Built-in gate {@value GatePipeline#REACHABLE}, always last: denies a
 * dispatch whose recipient has no address for the channel (an email
 * recipient without {@code to}, a phone recipient without a number, a push
 * recipient without any target). A push recipient naming a user counts as
 * reachable; whether the user has devices is known only at send time.
 */
public final class ReachableGate implements ChannelGate {

    @Override
    public String id() {
        return GatePipeline.REACHABLE;
    }

    @Override
    public GateKind kind() {
        return GateKind.POLICY;
    }

    @Override
    public GateResult evaluate(GateContext context) {
        return reachable(context.recipient().recipient()) ? GateResult.allow() : GateResult.deny("no address");
    }

    static boolean reachable(Recipient recipient) {
        return switch (recipient) {
            case EmailRecipient email -> hasText(email.to());
            case SmsRecipient sms -> hasText(sms.phoneNumber());
            case WhatsAppRecipient whatsApp -> hasText(whatsApp.phoneNumber());
            case PushRecipient push -> hasText(push.deviceToken()) || hasAny(push.deviceTokens())
                    || hasText(push.topic()) || hasText(push.condition()) || hasText(push.fid())
                    || hasText(push.userId());
        };
    }

    private static boolean hasAny(List<String> values) {
        return values != null && values.stream().anyMatch(ReachableGate::hasText);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
