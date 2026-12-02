package com.superagent.plugin.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Standards and work types a plugin brings built in: every company gets them, they can be changed and switched off but
 * not deleted or renamed, and one nobody has changed follows the plugin's newer text. A work type is a skill whose text
 * opens with a {@code worktype:} block.
 */
public interface BuiltInSkills {

    List<SkillSeed> skills();

    /** A picture a seed names, from the plugin's own resources ({@code /skills/builtin/<name>}). */
    default byte[] image(String name) {
        return bytes("/skills/builtin/" + name);
    }

    /** A resource of the plugin's jar, by absolute path. */
    default byte[] bytes(String path) {
        try (InputStream in = getClass().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("missing plugin resource " + path);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    default String text(String path) {
        return new String(bytes(path), StandardCharsets.UTF_8);
    }

    /** {@code images}: pictures its text refers to as {@code images/<name>}, copied in when it is seeded. */
    record SkillSeed(String name, String description, String category, String content, List<String> images) {
    }
}
