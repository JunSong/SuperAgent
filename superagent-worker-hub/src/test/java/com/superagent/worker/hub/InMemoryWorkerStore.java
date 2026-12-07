package com.superagent.worker.hub;

import com.superagent.core.worker.Worker;
import com.superagent.core.worker.WorkerStore;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** The store, in memory. */
final class InMemoryWorkerStore implements WorkerStore {

    record Row(Worker worker, String hash) {
    }

    final Map<String, Row> rows = new ConcurrentHashMap<>();
    volatile String registrationHash;

    @Override public void create(Worker w, String hash) { rows.put(w.id(), new Row(w, hash)); }
    @Override public Optional<Worker> find(String id) { return Optional.ofNullable(rows.get(id)).map(Row::worker); }
    private final Map<String, String> options = new java.util.concurrent.ConcurrentHashMap<>();
    @Override public Optional<String> options(String id) { return Optional.ofNullable(options.get(id)); }
    @Override public void setOptions(String id, String o) { options.put(id, o); }
    @Override public List<Worker> list() { return rows.values().stream().map(Row::worker).toList(); }
    @Override public Optional<Worker> byCredentialHash(String hash) {
        return rows.values().stream().filter(r -> r.hash().equals(hash)).map(Row::worker).findFirst();
    }
    @Override public void setState(String id, Worker.State state) {
        rows.computeIfPresent(id, (k, r) -> new Row(r.worker().withState(state), r.hash()));
    }
    @Override public void setCredential(String id, String hash) {
        rows.computeIfPresent(id, (k, r) -> new Row(r.worker(), hash));
    }
    @Override public void registered(String id, String name, String isolation, int capacity, String version, String info,
                                     Instant at) {
        rows.computeIfPresent(id, (k, r) -> new Row(new Worker(id, r.worker().kind(), name, isolation, capacity,
                r.worker().state(), version, info, at, r.worker().createdAt(), r.worker().companyId(), r.worker().ownerId()),
                r.hash()));
    }
    @Override public void seen(String id, Instant at) {
        rows.computeIfPresent(id, (k, r) -> {
            Worker w = r.worker();
            return new Row(new Worker(id, w.kind(), w.name(), w.isolation(), w.capacity(), w.state(), w.version(), w.info(),
                    at, w.createdAt(), w.companyId(), w.ownerId()), r.hash());
        });
    }
    @Override public Optional<String> registrationTokenHash() { return Optional.ofNullable(registrationHash); }
    @Override public void setRegistrationToken(String hash, String createdBy, Instant at) { registrationHash = hash; registrationAt = at; }
    @Override public Optional<Instant> registrationTokenCreatedAt() { return Optional.ofNullable(registrationAt); }
    private Instant registrationAt;
}
