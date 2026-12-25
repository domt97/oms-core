package com.dotran.oms.core.rest.client;

/**
 * Told about every failed fetch of a service's own token, e.g. to count {@code <service>.service.token.failures{reason}}
 * without oms-core depending on a metrics library. It gets the reason only, never the answer or a header. Called on the
 * thread of the caller that fetched, after the client's lock is released, inside a try/catch: an exception here is logged
 * by its class and changes nothing.
 */
@FunctionalInterface
public interface ServiceTokenFailureListener {

    ServiceTokenFailureListener NONE = reason -> { };

    void failed(FailureReason reason);

    enum FailureReason {
        /** The identity provider refused the client (4xx except 408 and 429): a wrong secret or client. Needs a person. */
        REFUSED,
        /** 408, 429, 5xx, no connection, or no answer in the time there was. */
        UNAVAILABLE,
        /** Any other status than 200, or a 200 without a usable token. */
        UNUSABLE_ANSWER,
        /** The calling thread was interrupted, e.g. at shutdown. */
        INTERRUPTED
    }
}
