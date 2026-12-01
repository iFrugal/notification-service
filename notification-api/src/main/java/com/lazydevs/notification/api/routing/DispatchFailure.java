package com.lazydevs.notification.api.routing;

import com.lazydevs.notification.api.model.FailureType;

/**
 * Why a send attempt of a dispatch failed (DD-43).
 *
 * @param failureType the classification; {@link FailureType#UNKNOWN} for {@code null}
 * @param errorCode   the provider's or the library's error code, or {@code null}
 * @param message     a redacted message, already free of addresses and secrets, or {@code null}
 * @since 1.5.0
 */
public record DispatchFailure(FailureType failureType, String errorCode, String message) {

    /** Longest {@link #describe()} stored on a dispatch. */
    public static final int MAX_ERROR_LENGTH = 2000;

    public DispatchFailure {
        failureType = failureType == null ? FailureType.UNKNOWN : failureType;
    }

    /** {@code errorCode: message}, cut to {@link #MAX_ERROR_LENGTH} characters, for the {@code lastError} column. */
    public String describe() {
        String text;
        if (errorCode == null) {
            text = message == null ? failureType.name() : message;
        } else {
            text = message == null ? errorCode : errorCode + ": " + message;
        }
        return text.length() <= MAX_ERROR_LENGTH ? text : text.substring(0, MAX_ERROR_LENGTH);
    }
}
