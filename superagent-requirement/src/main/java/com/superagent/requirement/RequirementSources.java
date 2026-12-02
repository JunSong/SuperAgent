package com.superagent.requirement;

import com.superagent.core.requirement.RequirementSource;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Every installed requirement source, by key; the built-in one first. A new source is just another bean. */
@Component
public class RequirementSources {

    private final Map<String, RequirementSource> byKey = new LinkedHashMap<>();

    public RequirementSources(List<RequirementSource> sources) {
        sources.stream().filter(s -> RequirementSource.BUILTIN.equals(s.key())).forEach(s -> byKey.put(s.key(), s));
        sources.forEach(s -> byKey.putIfAbsent(s.key(), s));
    }

    public Optional<RequirementSource> find(String key) {
        return Optional.ofNullable(byKey.get(key));
    }

    public RequirementSource builtin() {
        return byKey.get(RequirementSource.BUILTIN);
    }

    public List<RequirementSource> all() {
        return List.copyOf(byKey.values());
    }
}
