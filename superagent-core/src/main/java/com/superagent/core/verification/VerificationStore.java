package com.superagent.core.verification;

import java.time.Instant;
import java.util.Optional;

/** Persistence SPI for verification codes; deliberately not company-scoped (see {@link VerificationCode}). */
public interface VerificationStore {

    void save(VerificationCode code);

    Optional<VerificationCode> latest(String phone);

    int countByPhoneSince(String phone, Instant since);

    int countByIpSince(String ip, Instant since);

    /** The end of the lock on this number, if it is locked at {@code now}. */
    Optional<Instant> lockedUntil(String phone, Instant now);

    /** Adds one failure; the code is locked once it reaches {@code lockAt}. Returns the new failure count. */
    int recordFailure(String id, int lockAt, Instant lockUntil);

    void markUsed(String id);

    int deleteCreatedBefore(Instant cutoff);
}
