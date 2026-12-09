package com.superagent.platform.apikey;

import com.superagent.platform.tenant.CompanyService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Periodically checks every enabled shared key: a 200 from either endpoint means the pool can use it. */
@Component
public class ApiKeyChecker {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyChecker.class);

    private final CompanyService companies;
    private final ApiKeyService keys;
    private final boolean enabled;
    private final long seconds;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "apikey-checker");
        t.setDaemon(true);
        return t;
    });

    public ApiKeyChecker(CompanyService companies, ApiKeyService keys,
                         @Value("${superagent.apikey.checker.enabled:true}") boolean enabled,
                         @Value("${superagent.apikey.checker.interval-seconds:600}") long seconds) {
        this.companies = companies;
        this.keys = keys;
        this.enabled = enabled;
        this.seconds = Math.max(60, seconds);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!enabled) {
            return;
        }
        scheduler.execute(() -> companies.forEach(() -> keys.list().stream().filter(k -> k.enabled())
                .forEach(k -> keys.refreshModelsNow(k.id()))));
        scheduler.scheduleWithFixedDelay(() -> companies.forEach(keys::checkAll), 60, seconds, TimeUnit.SECONDS);
        log.info("api key checker started (every {}s)", seconds);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }
}
