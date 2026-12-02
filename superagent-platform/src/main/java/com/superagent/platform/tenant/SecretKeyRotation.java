package com.superagent.platform.tenant;

import com.superagent.core.security.SecretCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** While the master key is being changed (a previous key is set), moves every company onto the new one at startup. */
@Component
class SecretKeyRotation {

    private static final Logger log = LoggerFactory.getLogger(SecretKeyRotation.class);

    private final SecretCipher cipher;

    SecretKeyRotation(SecretCipher cipher) {
        this.cipher = cipher;
    }

    @EventListener(ApplicationReadyEvent.class)
    void rotate() {
        int moved = cipher.rotate();
        if (moved > 0) {
            log.warn("Master key change: {} companies' data keys re-wrapped with the new key. Keep "
                    + "SUPERAGENT_SECRET_PREVIOUS_KEY until no v1 secret is left on the old one, then remove it.", moved);
        }
    }
}
