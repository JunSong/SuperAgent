package com.superagent.event.orgsync;

import com.superagent.core.error.BusyException;
import com.superagent.core.error.ConflictException;
import com.superagent.core.org.Department;
import com.superagent.core.org.DepartmentMember;
import com.superagent.core.org.OrgStore;
import com.superagent.core.org.OrgSyncRun;
import com.superagent.core.org.OrgSyncRunStore;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.PhoneNumbers;
import com.superagent.core.user.User;
import com.superagent.core.user.UserIdentity;
import com.superagent.core.user.UserIdentityStore;
import com.superagent.core.user.UserSource;
import com.superagent.core.user.UserStore;
import com.superagent.platform.integration.IntegrationService;
import com.superagent.platform.org.OrgSuiteService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pulls the chosen office suite's address book into the current company: departments, people and their managers.
 * The directory is the source: accounts matched on a strong identifier (directory id, bound identity, phone or
 * email) have their placement overwritten (administrator accounts are left untouched), new people get an account,
 * and people who have left are disabled.
 */
@Service
public class OrgSyncService {

    private static final Logger log = LoggerFactory.getLogger(OrgSyncService.class);

    private final List<DirectoryClient> clients;
    private final IntegrationService integrations;
    private final OrgSuiteService suite;
    private final OrgStore store;
    private final UserStore users;
    private final OrgSyncRunStore runs;
    private final SystemSettingStore settings;
    private com.superagent.core.audit.AuditRecorder audit; // null in tests: nothing to record
    private UserIdentityStore identities; // null in tests: no bound-identity matching
    private org.springframework.context.ApplicationEventPublisher events; // null in tests: nobody told
    private final Set<String> running = ConcurrentHashMap.newKeySet();

    OrgSyncService(List<DirectoryClient> clients, IntegrationService integrations, OrgSuiteService suite,
                   OrgStore store, UserStore users, OrgSyncRunStore runs, SystemSettingStore settings) {
        this.clients = clients;
        this.integrations = integrations;
        this.suite = suite;
        this.store = store;
        this.users = users;
        this.runs = runs;
        this.settings = settings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAudit(com.superagent.core.audit.AuditRecorder audit) {
        this.audit = audit;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setIdentities(UserIdentityStore identities) {
        this.identities = identities;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
    }

    private com.superagent.core.sandbox.SandboxOwners sandboxes; // null in tests: no persistent sandboxes

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setSandboxes(com.superagent.core.sandbox.SandboxOwners sandboxes) {
        this.sandboxes = sandboxes;
    }

    /** Whether this company's scheduled sync should run now. */
    public boolean scheduled() {
        return suite.get().provider() != null && suite.get().autoSync();
    }

    /** The last few syncs, newest first, for the history on the sync settings. */
    public List<OrgSyncRun> recent(int limit) {
        return runs.recent(Math.max(1, Math.min(limit, 50)));
    }

    /** Whether a failed automatic sync is due for its next attempt (two retries, backing off). */
    public boolean retryDue() {
        String at = settings.all().get(OrgSuiteService.SYNC_RETRY_AT);
        if (at == null || at.isBlank() || !scheduled() || failures() >= 3) {
            return false;
        }
        try {
            return !Instant.now().isBefore(Instant.parse(at));
        } catch (java.time.format.DateTimeParseException notAStamp) {
            return false;
        }
    }

    private int failures() {
        try {
            return Integer.parseInt(settings.all().getOrDefault(OrgSuiteService.SYNC_FAILURES, "0"));
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    private static java.time.Duration backoff(int failures) {
        return java.time.Duration.ofMinutes(failures == 1 ? 1 : failures == 2 ? 5 : 15);
    }

    /** Runs one sync for the current company and logs it; a failure is recorded in the run, not thrown. */
    public OrgSyncRun sync() {
        String provider = suite.provider();
        if (provider == null) {
            throw new ConflictException("No office suite is chosen for the organisation");
        }
        String company = TenantContext.require();
        if (!running.add(company)) {
            throw new BusyException("A directory sync is already running");
        }
        Instant started = Instant.now();
        try {
            DirectoryClient client = clients.stream().filter(c -> c.provider().equals(provider)).findFirst()
                    .orElseThrow(() -> new ConflictException("No directory client for " + provider));
            DirectorySnapshot snapshot = client.fetch(integrations);
            int[] counts = apply(provider, snapshot);
            return finish(new OrgSyncRun(UUID.randomUUID().toString(), provider, started, Instant.now(), "ok",
                    snapshot.departments().size(), counts[0], counts[1], counts[2], null));
        } catch (Exception e) {
            log.warn("directory sync ({}) failed for {}: {}", provider, company, e.toString());
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return finish(new OrgSyncRun(UUID.randomUUID().toString(), provider, started, Instant.now(), "failed",
                    0, 0, 0, 0, reason.length() > 500 ? reason.substring(0, 500) : reason));
        } finally {
            running.remove(company);
        }
    }

    private OrgSyncRun finish(OrgSyncRun run) {
        runs.save(run);
        settings.put("org.sync.lastAt", run.finishedAt().toString());
        settings.put(OrgSuiteService.SYNC_STATUS, run.status());
        settings.put(OrgSuiteService.SYNC_ERROR, run.error() == null ? "" : run.error());
        if ("ok".equals(run.status())) {
            if (events != null && (run.added() + run.updated() + run.disabled()) > 0) {
                // Departments, phones, emails or accounts changed: permission decisions start afresh.
                events.publishEvent(new com.superagent.core.permission.SubjectChanged(TenantContext.require(), null,
                        "org-sync"));
            }
            settings.put("org.sync.added", String.valueOf(run.added()));
            settings.put("org.sync.updated", String.valueOf(run.updated()));
            settings.put(OrgSuiteService.SYNC_DISABLED, String.valueOf(run.disabled()));
            settings.put(OrgSuiteService.SYNC_FAILURES, "0");
            settings.put(OrgSuiteService.SYNC_RETRY_AT, "");
        } else {
            // An automatic sync that failed gets two more tries, backing off; a hand-run one is not retried.
            int failures = failures() + 1;
            settings.put(OrgSuiteService.SYNC_FAILURES, String.valueOf(failures));
            settings.put(OrgSuiteService.SYNC_RETRY_AT, failures < 3 && suite.get().autoSync()
                    ? run.finishedAt().plus(backoff(failures)).toString() : "");
        }
        if (audit != null) {
            audit.record(com.superagent.core.audit.AuditRecorder.SYSTEM, "org.sync", "org", run.provider(),
                    run.provider(), "status=" + run.status() + "; added=" + run.added() + "; updated=" + run.updated()
                            + "; disabled=" + run.disabled() + (run.error() == null ? "" : "; error=" + run.error()));
        }
        return run;
    }

    /** @return {added, updated, disabled} people */
    private int[] apply(String provider, DirectorySnapshot snapshot) {
        Instant now = Instant.now();
        Map<String, Department> mine = new HashMap<>();
        store.departments().stream().filter(d -> provider.equals(d.provider()))
                .forEach(d -> mine.put(d.externalId(), d));
        Map<String, String> deptIds = new HashMap<>();
        snapshot.departments().forEach(d -> deptIds.put(d.id(),
                mine.containsKey(d.id()) ? mine.get(d.id()).id() : UUID.randomUUID().toString()));
        int order = 0;
        for (DirectorySnapshot.Dept d : snapshot.departments()) {
            Department old = mine.get(d.id());
            store.saveDepartment(new Department(deptIds.get(d.id()), provider, d.id(), d.name(),
                    d.parentId() == null ? null : deptIds.get(d.parentId()), order += 10,
                    old == null ? null : old.managerUserId(), old == null ? now : old.createdAt(), now));
        }
        String prefix = provider + ":";
        List<User> everyone = users.listUsers();
        Map<String, User> byExternal = new HashMap<>();
        everyone.stream().filter(u -> u.externalId() != null && u.externalId().startsWith(prefix))
                .forEach(u -> byExternal.put(u.externalId(), u));
        Map<String, List<DepartmentMember>> memberships = new HashMap<>();
        store.memberships().forEach(m -> memberships.computeIfAbsent(m.userId(), k -> new ArrayList<>()).add(m));
        int added = 0;
        int updated = 0;
        Map<String, String> userByExternal = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (DirectorySnapshot.Person p : snapshot.people()) {
            if (!p.active()) {
                continue;
            }
            String phone = phone(p.phone());
            String email = email(p.email());
            User u = byExternal.get(prefix + p.id());
            if (u == null && phone != null) {
                u = users.findByPhone(phone).orElse(null);
            }
            if (u == null && email != null) {
                u = users.findByEmail(email).orElse(null);
            }
            if (u == null && identities != null) {
                u = identities.find(provider, p.id()).flatMap(id -> users.findById(id.userId())).orElse(null);
            }
            boolean isNewUser = false;
            if (u == null) {
                // The directory is the source: a person it has is an account straight away, with the status it reports.
                u = createUser(provider, p, phone, now);
                isNewUser = true;
                added++;
            }
            boolean changed = false;
            if (u.source() == UserSource.DIRECTORY && (!u.enabled() || u.leftAt() != null)) {
                u = users.save(u.withEnabled(true).withLeftAt(null));
                changed = true;
            }
            seen.add(u.id());
            userByExternal.put(p.id(), u.id());
            // Never let synced placement or manager changes touch an administrator account automatically.
            if (!u.isAdmin()
                    && syncMemberships(u.id(), p, deptIds, memberships.getOrDefault(u.id(), List.of()))) {
                changed = true;
            }
            if (changed && !isNewUser && !isNew(u, now)) {
                updated++;
            }
        }
        // The directory overwrites the direct manager too: cleared when it has none, set to the resolved person.
        for (DirectorySnapshot.Person p : snapshot.people()) {
            if (!p.active()) {
                continue;
            }
            String userId = userByExternal.get(p.id());
            if (userId == null) {
                continue;
            }
            String managerId = p.managerId() == null ? null : userByExternal.get(p.managerId());
            if (userId.equals(managerId)) {
                managerId = null;
            }
            User u = users.findById(userId).orElse(null);
            if (u != null && !u.isAdmin() && !Objects.equals(u.managerUserId(), managerId)) {
                users.save(u.withManager(managerId));
            }
        }
        int disabled = 0;
        for (User u : everyone) {
            if (u.source() == UserSource.DIRECTORY && u.enabled() && u.externalId() != null
                    && u.externalId().startsWith(prefix) && !seen.contains(u.id())) {
                users.save(u.withEnabled(false).withLeftAt(now));
                disabled++;
                if (events != null) {
                    // Offboarding: the handover and session rules hear about it the same way as a deleted account.
                    events.publishEvent(new com.superagent.core.tenant.EmployeeLeft(TenantContext.require(), u.id()));
                }
            }
        }
        return new int[]{added, updated, disabled};
    }

    /** A directory person the company has no account for yet: created here, with what the directory reports. */
    private User createUser(String provider, DirectorySnapshot.Person p, String phone, Instant now) {
        String name = p.name() == null || p.name().isBlank() ? p.id() : p.name();
        String storedPhone = phone != null && !users.phoneInUse(phone, null) ? phone : null;
        String externalId = provider + ":" + p.id();
        User created = users.save(new User(UUID.randomUUID().toString(), username(provider, p.id()), name,
                Set.of("USER"), true, null, storedPhone, externalId, UserSource.DIRECTORY, now, now));
        if (sandboxes != null) {
            sandboxes.assignPersonal(created.id());
        }
        bindIdentity(created, provider, p, now);
        return created;
    }

    /** Binds the directory person to an existing account so later syncs find it without guessing again. */
    private void bindIdentity(User user, String provider, DirectorySnapshot.Person p, Instant now) {
        if (identities == null || identities.find(provider, p.id()).isPresent()
                || identities.listByUser(user.id()).stream().anyMatch(i -> i.provider().equals(provider))) {
            return;
        }
        String name = p.name() == null || p.name().isBlank() ? p.id() : p.name();
        identities.save(new UserIdentity(user.id(), provider, p.id(), name, now, now));
    }

    private String username(String provider, String externalId) {
        String base = provider + "_" + externalId.replaceAll("[^A-Za-z0-9_.-]", "");
        String name = base;
        for (int i = 2; users.findByUsername(name).isPresent(); i++) {
            name = base + "_" + i;
        }
        return name;
    }

    /** Replaces the person's placement with the directory's: departments, primary department and title. */
    private boolean syncMemberships(String userId, DirectorySnapshot.Person p, Map<String, String> deptIds,
                                    List<DepartmentMember> current) {
        String title = p.title() == null || p.title().isBlank() ? null : p.title().strip();
        List<DepartmentMember> rows = new ArrayList<>();
        for (String ext : p.departmentIds()) {
            String id = deptIds.get(ext);
            if (id != null && rows.stream().noneMatch(m -> m.departmentId().equals(id))) {
                rows.add(new DepartmentMember(userId, id, rows.isEmpty(), title));
            }
        }
        Set<String> before = new HashSet<>();
        current.forEach(m -> before.add(m.departmentId() + "|" + m.primary() + "|" + m.title()));
        Set<String> after = new HashSet<>();
        rows.forEach(m -> after.add(m.departmentId() + "|" + m.primary() + "|" + m.title()));
        if (before.equals(after)) {
            return false;
        }
        store.setMemberships(userId, rows);
        return true;
    }

    private static boolean isNew(User u, Instant now) {
        return u.createdAt() != null && u.createdAt().equals(now);
    }

    private static String phone(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return PhoneNumbers.normalize(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String email(String raw) {
        return raw == null || raw.isBlank() ? null : raw.strip().toLowerCase(java.util.Locale.ROOT);
    }
}
