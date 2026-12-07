package com.superagent.server;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The line between the core and the plugins (superagent-plugins/*), checked on the sources: the core names no plugin, so a kind of
 * task is added or taken away without touching it; a plugin builds only on plugin-api (and what that brings: core,
 * api, runtime), never on the core's modules.
 */
class PluginBoundaryTest {

    private static final Path ROOT = Path.of("").toAbsolutePath().getParent();
    /** Where the plugins live; the other superagent-* directories are the core. */
    private static final String PLUGINS = "superagent-plugins";

    /** What only a plugin may say: its kinds, its packages, its classes. */
    private static final Pattern PLUGIN_NAMES = Pattern.compile("\"coding\"|\"complex\"|com\\.superagent\\.plugin\\.(coding|complex|writing)"
            + "|\\b(CodingHarness|CodingState|ComplexTasks|WritingChecks|WritingSkills|WritingReviewers|GenrePack|ArticleChecks)\\b");

    /** What a plugin's main code may import from the platform. */
    private static final Pattern ALLOWED = Pattern.compile("com\\.superagent\\.(core|api|runtime|plugin)\\b.*");
    private static final Pattern IMPORT = Pattern.compile("^import (?:static )?(com\\.superagent\\.[\\w.]+)", Pattern.MULTILINE);

    @Test
    void theCoreNamesNoPlugin() throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> modules = Files.list(ROOT)) {
            for (Path module : modules.filter(p -> p.getFileName().toString().startsWith("superagent-")
                    && !p.getFileName().toString().equals(PLUGINS)).toList()) {
                for (Path dir : List.of(module.resolve("src/main/java"), module.resolve("src/main/resources/static/js"))) {
                    scan(dir, found);
                }
                Path index = module.resolve("src/main/resources/static/index.html");
                if (Files.exists(index)) {
                    check(index, found);
                }
            }
        }
        assertThat(found).as("plugin names in the core").isEmpty();
    }

    @Test
    void aPluginBuildsOnlyOnPluginApi() throws IOException {
        List<String> found = new ArrayList<>();
        List<Path> plugins;
        try (Stream<Path> dirs = Files.list(ROOT.resolve(PLUGINS))) {
            plugins = dirs.filter(p -> Files.exists(p.resolve("pom.xml"))).toList();
        }
        assertThat(plugins).extracting(p -> p.getFileName().toString()).contains("coding", "writing", "complex");
        Pattern dependency = Pattern.compile("<dependency>\\s*<groupId>com\\.superagent</groupId>\\s*<artifactId>([\\w-]+)</artifactId>(.*?)</dependency>",
                Pattern.DOTALL);
        for (Path plugin : plugins) {
            Matcher m = dependency.matcher(Files.readString(plugin.resolve("pom.xml")));
            while (m.find()) {
                if (!m.group(1).equals("superagent-plugin-api") && !m.group(2).contains("<scope>test</scope>")) {
                    found.add(plugin.getFileName() + "/pom.xml depends on " + m.group(1));
                }
            }
            String own = "com.superagent.plugin." + plugin.getFileName();
            try (Stream<Path> files = Files.walk(plugin.resolve("src/main/java"))) {
                for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    Matcher i = IMPORT.matcher(Files.readString(f));
                    while (i.find()) {
                        String name = i.group(1);
                        if (!name.startsWith(own) && !ALLOWED.matcher(name).matches()
                                || name.startsWith("com.superagent.plugin.") && !name.startsWith("com.superagent.plugin.api") && !name.startsWith(own)) {
                            found.add(ROOT.relativize(f) + " imports " + name);
                        }
                    }
                }
            }
        }
        assertThat(found).as("plugins reaching past plugin-api").isEmpty();
    }

    private static void scan(Path dir, List<String> found) throws IOException {
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") || p.toString().endsWith(".js")).toList()) {
                check(f, found);
            }
        }
    }

    private static void check(Path f, List<String> found) throws IOException {
        String[] lines = Files.readString(f).split("\n", -1);
        for (int n = 0; n < lines.length; n++) {
            Matcher m = PLUGIN_NAMES.matcher(lines[n]);
            if (m.find()) {
                found.add(ROOT.relativize(f) + ":" + (n + 1) + " " + m.group());
            }
        }
    }

    /**
     * A plugin reaches files through the workspace interface (WorkspaceFiles), never the machine's own file system: a
     * task's workspace may be on another machine, and the interface is where links and paths out of it are refused.
     */
    @Test
    void aPluginTouchesNoFilesDirectly() throws IOException {
        Pattern direct = Pattern.compile("\\bjava\\.nio\\.file\\.Files\\b|\\bFiles\\.[a-zA-Z]+\\(|\\.toRealPath\\(|\\.toFile\\(\\)");
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(ROOT.resolve(PLUGINS))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/java/")).toList()) {
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    if (direct.matcher(lines.get(i)).find()) {
                        found.add(ROOT.relativize(f) + ":" + (i + 1));
                    }
                }
            }
        }
        assertThat(found).as("direct file access in a plugin").isEmpty();
    }
}
