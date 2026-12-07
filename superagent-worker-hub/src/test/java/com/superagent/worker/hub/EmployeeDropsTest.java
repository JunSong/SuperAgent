package com.superagent.worker.hub;

import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.EmployeeLeft;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.worker.EmployeeDropStore;
import com.superagent.runtime.process.LocalProcessLauncher;
import com.superagent.runtime.workspace.LocalWorkspaceFiles;
import com.superagent.worker.WorkerSession;
import com.superagent.worker.protocol.Loopback;
import com.superagent.worker.protocol.Message;
import com.superagent.worker.protocol.Wire;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** v0.4 §6 user.drop: a connected Worker removes a departed employee's workspaces at once; one away then, when back. */
class EmployeeDropsTest {

    private final InMemoryWorkerStore store = new InMemoryWorkerStore();
    private final String company = "c-" + java.util.UUID.randomUUID();

    /** Who left, per company, in memory. */
    private final List<String[]> left = new ArrayList<>();
    private final EmployeeDropStore drops = new EmployeeDropStore() {
        @Override public synchronized void add(String userId, Instant at) { left.add(new String[]{TenantContext.require(), userId, at.toString()}); }
        @Override public synchronized List<String> since(Instant from) {
            return left.stream().filter(r -> r[0].equals(TenantContext.require()) && !Instant.parse(r[2]).isBefore(from))
                    .map(r -> r[1]).toList();
        }
    };

    private EmployeeDrops drops(WorkerRegistry registry) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("drops", drops, "companies", new CompanyStore() {
            @Override public List<Company> list() { return List.of(new Company(company, company, true, null, null, null, null, Instant.now(), Instant.now())); }
            @Override public Optional<Company> find(String id) { return list().stream().filter(c -> c.id().equals(id)).findFirst(); }
            @Override public Company save(Company c) { return c; }
        }));
        return new EmployeeDrops(registry, beans.getBeanProvider(EmployeeDropStore.class), beans.getBeanProvider(CompanyStore.class));
    }

    /** The Worker {@code credential} connects, its workspaces in {@code workspaces}. */
    private void connect(WorkerRegistry registry, WorkerService service, String credential, String id, Path workspaces) throws Exception {
        WorkerConnection conn = new WorkerConnection(service.authenticate(credential).orElseThrow(), service, registry);
        WorkerSession machine = new WorkerSession(new LocalProcessLauncher(null), new LocalWorkspaceFiles());
        machine.workspaces(workspaces);
        Loopback.Pair pair = Loopback.join(conn, machine);
        conn.attach(pair.a());
        machine.attach(pair.b());
        pair.b().send(new Message.Register("w", Wire.MAJOR, Wire.MINOR, List.of(), Map.of("workspaces", workspaces.toString())));
        await().atMost(Duration.ofSeconds(5)).until(() -> registry.link(id).isPresent());
    }

    @Test
    void aConnectedWorkerDropsAtOnceAndOneAwayWhenItsBack(@TempDir Path tmp) throws Exception {
        try (WorkerRegistry registry = new WorkerRegistry()) {
            WorkerService service = new WorkerService(store, registry);
            EmployeeDrops employeeDrops = drops(registry);
            WorkerService.Registered w = service.register("w", Map.of(), "1." + Wire.MINOR);
            Path workspaces = tmp.resolve("workspaces");
            Path first = Files.createDirectories(workspaces.resolve(company + "/u-1/chats/s1"));
            connect(registry, service, w.credential(), w.worker().id(), workspaces);

            TenantContext.run(company, () -> employeeDrops.left(new EmployeeLeft(company, "u-1")));
            await().atMost(Duration.ofSeconds(5)).until(() -> !Files.exists(first.getParent().getParent()));

            // Away (last seen an hour ago, so before u-2 left): told when it connects again.
            registry.disconnect(w.worker().id());
            store.seen(w.worker().id(), Instant.now().minus(Duration.ofHours(1)));
            TenantContext.run(company, () -> employeeDrops.left(new EmployeeLeft(company, "u-2")));
            Path second = Files.createDirectories(workspaces.resolve(company + "/u-2/tasks/t1"));
            Path stays = Files.createDirectories(workspaces.resolve(company + "/u-3/tasks/t2"));
            connect(registry, service, w.credential(), w.worker().id(), workspaces);
            await().atMost(Duration.ofSeconds(5)).until(() -> !Files.exists(second.getParent().getParent()));
            assertThat(stays).exists();
        }
    }
}
