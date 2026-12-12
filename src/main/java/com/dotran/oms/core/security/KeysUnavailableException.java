package com.dotran.oms.core.security;

import com.nimbusds.jose.KeySourceException;

/** No usable signing key: none was ever loaded, or the last ones are older than cache TTL + outage tolerance (503). */
final class KeysUnavailableException extends KeySourceException {

    KeysUnavailableException() {
        super("No signing keys available");
    }
}
