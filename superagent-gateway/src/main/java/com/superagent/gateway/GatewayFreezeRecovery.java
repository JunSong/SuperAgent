package com.superagent.gateway;

import com.superagent.core.gateway.GatewayMetering;
import com.superagent.core.gateway.GatewayPeriods;
import com.superagent.platform.tenant.CompanyService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Releases ledger freezes that would otherwise stick forever after a process death or an unresolved
 * vendor error: stale RESERVED/SENDING (in-flight leftovers) and PENDING_RECONCILIATION past the
 * company takeover window from {@link GatewayPolicyService}.
 */
@Component
public class GatewayFreezeRecovery {

    private static final Logger log = LoggerFactory.getLogger(GatewayFreezeRecovery.class);

    /** How long an in-flight reserve may sit before we treat the process as gone. */
    static final Duration IN_FLIGHT_MAX_AGE = Duration.ofHours(2);

    private final CompanyService companies;
    private final GatewayPolicyService policy;
    private final GatewayMetering metering;
    private final Clock clock;
    private final boolean enabled;
    private final long intervalMinutes;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "gateway-freeze-recovery");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public GatewayFreezeRecovery(
            CompanyService companies,
            GatewayPolicyService policy,
            GatewayMetering metering,
            Clock clock,
            @Value("${superagent.gateway.freeze-recovery.enabled:true}") boolean enabled,
            @Value("${superagent.gateway.freeze-recovery.interval-minutes:15}") long intervalMinutes) {
        this.companies = companies;
        this.policy = policy;
        this.metering = metering;
        this.clock = clock;
        this.enabled = enabled;
        this.intervalMinutes = Math.max(1, intervalMinutes);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!enabled) {
            log.info("gateway freeze recovery disabled");
            return;
        }
        scheduler.scheduleWithFixedDelay(this::tickSafely, intervalMinutes, intervalMinutes, TimeUnit.MINUTES);
        log.info("gateway freeze recovery started (interval={}m)", intervalMinutes);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }

    /** Visible for tests. */
    int tickOnce() {
        int[] touched = {0};
        companies.forEach(() -> {
            if (recoverCurrentCompany() > 0) {
                touched[0]++;
            }
        });
        return touched[0];
    }

    private void tickSafely() {
        try {
            tickOnce();
        } catch (RuntimeException e) {
            log.warn("gateway freeze recovery tick failed: {}", e.getMessage());
        }
    }

    private int recoverCurrentCompany() {
        String period = GatewayPeriods.current(clock);
        int inFlight = metering.releaseStaleInFlight(period, IN_FLIGHT_MAX_AGE);
        // Policy stores business days; until a calendar is wired, treat each as one calendar day.
        Duration pendingAge = Duration.ofDays(Math.max(1, policy.get().pendingCompanyTakeoverAfterBusinessDays()));
        int pending = metering.releaseStalePending(period, pendingAge);
        if (inFlight > 0 || pending > 0) {
            log.info("gateway freeze recovery period={} inFlight={} pending={}", period, inFlight, pending);
        }
        return inFlight + pending;
    }
}
