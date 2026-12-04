package com.superagent.requirement;

import com.superagent.core.requirement.Requirement;
import com.superagent.core.requirement.RequirementSource;
import com.superagent.core.requirement.RequirementStatus;
import com.superagent.core.requirement.RequirementStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Requirements kept in SuperAgent's own database: the default source, and the only one agents advance on their own. */
@Component
public class BuiltinRequirementSource implements RequirementSource {

    private final RequirementStore store;

    public BuiltinRequirementSource(RequirementStore store) {
        this.store = store;
    }

    @Override
    public String key() {
        return BUILTIN;
    }

    @Override
    public String label() {
        return "内置";
    }

    @Override
    public Capabilities capabilities() {
        return new Capabilities(true, true, true, true);
    }

    @Override
    public Listing list(SourceBinding binding) {
        return Listing.of(store.list(RequirementSource.scopeOf(binding.projectId())));
    }

    @Override
    public Optional<Requirement> get(SourceBinding binding, String key) {
        return store.find(RequirementSource.scopeOf(binding.projectId()), key);
    }

    @Override
    public Requirement create(SourceBinding binding, Draft d) {
        Instant now = Instant.now();
        return store.create(RequirementSource.scopeOf(binding.projectId()), number -> new Requirement(
                UUID.randomUUID().toString(), binding.projectId(), BUILTIN, String.valueOf(number), d.title(), d.description(), RequirementStatus.TODO,
                d.approved() ? null : com.superagent.core.requirement.NeedsYou.APPROVE, null, d.priority(), d.approved(),
                d.origin(), d.owner(), d.createdBy(), null, List.of(), now, now));
    }

    @Override
    public Requirement save(SourceBinding binding, Requirement r) {
        store.save(r);
        return r;
    }

    @Override
    public void delete(SourceBinding binding, String key) {
        store.delete(RequirementSource.scopeOf(binding.projectId()), key);
    }
}
