package com.superagent.worker.hub;

import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.EmployeeLeft;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.EmployeeDropStore;
import com.superagent.worker.remote.WorkerLink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * v0.4 §6 {@code user.drop}: when an employee leaves, every connected Worker removes their workspaces and CLI session
 * caches; who left is kept, so a Worker away then is told when it's back (all who left since it was last seen: a
 * drop twice removes nothing more).
 */
@Component
public class EmployeeDrops {

    private static final Logger log = LoggerFactory.getLogger(EmployeeDrops.class);
    /** Taken off "last seen": a heartbeat's lag, so none who left just before it went away is missed. */
    static final Duration MARGIN = Duration.ofMinutes(1);

    private final WorkerRegistry registry;
    private final EmployeeDropStore drops; // null in tests: none kept
    private final CompanyStore companies;  // null in tests

    public EmployeeDrops(WorkerRegistry registry, ObjectProvider<EmployeeDropStore> drops, ObjectProvider<CompanyStore> companies) {
        this.registry = registry;
        this.drops = drops.getIfAvailable();
        this.companies = companies.getIfAvailable();
        registry.onReturn((link, seenBefore) -> Thread.ofVirtual().start(() -> cameBack(link, seenBefore)));
    }

    private WorkerService workers; // null in tests: none revoked

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setWorkers(WorkerService workers) {
        this.workers = workers;
    }

    @EventListener
    public void left(EmployeeLeft e) {
        if (workers != null) {
            workers.revokeOwnedBy(e.companyId(), e.userId()); // v0.4 §7: their own computers stop with them
        }
        if (drops != null) {
            TenantContext.run(e.companyId(), () -> drops.add(e.userId(), Instant.now()));
        }
        for (String worker : registry.online()) {
            registry.link(worker).ifPresent(link -> send(link, e.companyId(), e.userId()));
        }
    }

    /** A Worker back after being away: told of everyone who left meanwhile, in every company. */
    void cameBack(WorkerLink link, Instant seenBefore) {
        if (drops == null || companies == null) {
            return;
        }
        Instant from = seenBefore.minus(MARGIN);
        companies.list().forEach(c -> {
            List<String> gone = TenantContext.call(c.id(), () -> drops.since(from));
            gone.forEach(user -> send(link, c.id(), user));
        });
    }

    private static void send(WorkerLink link, String company, String userId) {
        String user = WorkspacePlacement.person(userId);
        try {
            link.dropUser(company, user);
        } catch (IOException ex) {
            log.warn("Worker {}: user.drop of {} not sent: {}", link.worker(), user, ex.getMessage()); // told when it's back
        }
    }
}
