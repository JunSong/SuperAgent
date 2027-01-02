package com.superagent.permission;

import com.superagent.core.permission.ResourceRef;
import com.superagent.core.permission.Subject;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * The subject's relation to a resource (owner / member / collaborator / viewer / …), as the owning module knows it.
 * Returns null when there is no relation. The relation is a fact, not a decision.
 */
@FunctionalInterface
public interface RelationResolver {

    RelationResolver NONE = (subject, resource) -> null;

    String resolve(Subject subject, ResourceRef resource);

    /**
     * The same answer for many resources of this type, by resource id (no entry: no relation). A type whose lists
     * get long answers it with a few queries instead of a few per resource.
     */
    default Map<String, String> resolveAll(Subject subject, Collection<ResourceRef> resources) {
        Map<String, String> out = new HashMap<>();
        for (ResourceRef resource : resources) {
            String relation = resolve(subject, resource);
            if (relation != null) {
                out.put(resource.id(), relation);
            }
        }
        return out;
    }
}
