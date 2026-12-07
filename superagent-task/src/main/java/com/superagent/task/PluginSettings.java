package com.superagent.task;

import com.superagent.core.settings.SystemSettingStore;
import com.superagent.plugin.api.SettingSpec;
import com.superagent.plugin.api.TaskKindPlugin;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The company's values of the settings the plugins declare (System settings → Tasks), kept with the other system
 * settings under {@code plugin.<kind>.<key>}. A value is checked against its declaration before it is kept.
 */
@Component
public class PluginSettings {

    private final SystemSettingStore store;
    private final Map<String, TaskKindPlugin> plugins = new LinkedHashMap<>();

    public PluginSettings(SystemSettingStore store, List<TaskKindPlugin> harnesses) {
        this.store = store;
        harnesses.stream().filter(h -> !h.settings().isEmpty()).forEach(h -> plugins.put(h.kind(), h));
    }

    /** The plugins that have settings, in their order. */
    public List<TaskKindPlugin> plugins() {
        return List.copyOf(plugins.values());
    }

    /** The company's value, or the setting's default (null for a setting the plugin doesn't declare). */
    public String value(String kind, String key) {
        SettingSpec spec = spec(kind, key);
        if (spec == null) {
            return null;
        }
        Map<String, String> all = store.all();
        String v = all.getOrDefault(storeKey(kind, key), all.get(legacyKey(kind, key)));
        return v == null ? spec.defaultValue() : v;
    }

    public Map<String, String> values(String kind) {
        Map<String, String> out = new LinkedHashMap<>();
        TaskKindPlugin h = plugins.get(kind);
        if (h != null) {
            h.settings().forEach(s -> out.put(s.key(), value(kind, s.key())));
        }
        return out;
    }

    /** Saves the given values (others stay); every one is checked first, so a refused save changes nothing. */
    public void save(String kind, Map<String, String> values) {
        Map<String, String> checked = new LinkedHashMap<>();
        values.forEach((key, raw) -> {
            SettingSpec spec = spec(kind, key);
            if (spec == null) {
                throw new IllegalArgumentException("没有这个设置：" + kind + " / " + key);
            }
            checked.put(storeKey(kind, key), check(spec, raw));
        });
        checked.forEach(store::put);
    }

    private SettingSpec spec(String kind, String key) {
        TaskKindPlugin h = plugins.get(kind);
        return h == null ? null : h.settings().stream().filter(s -> s.key().equals(key)).findFirst().orElse(null);
    }

    /** Where the value was kept before task kinds became plugins: read until the setting is saved again. */
    private static String legacyKey(String kind, String key) {
        return "task." + kind + "." + key;
    }

    private static String storeKey(String kind, String key) {
        return "plugin." + kind + "." + key;
    }

    /** The value as kept (null: back to the default), or why it can't be. */
    static String check(SettingSpec spec, String raw) {
        String v = raw == null ? "" : raw.strip();
        if (v.isEmpty()) {
            return null;
        }
        return switch (spec.type()) {
            case INTEGER, DECIMAL -> {
                double d;
                try {
                    d = Double.parseDouble(v);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(spec.label() + "要是一个数字");
                }
                if (spec.type() == SettingSpec.Type.INTEGER && d != Math.rint(d)) {
                    throw new IllegalArgumentException(spec.label() + "要是整数");
                }
                if ((spec.min() != null && d < spec.min()) || (spec.max() != null && d > spec.max())) {
                    throw new IllegalArgumentException(spec.label() + "要在 " + num(spec.min()) + " 到 " + num(spec.max()) + " 之间");
                }
                yield spec.type() == SettingSpec.Type.INTEGER ? String.valueOf((long) d) : String.valueOf(d);
            }
            case BOOLEAN -> String.valueOf(Boolean.parseBoolean(v));
            case TEXT -> v;
            case PATHS -> paths(spec, v);
        };
    }

    private static String num(Double d) {
        return d == null ? "" : d == Math.rint(d) ? String.valueOf(d.longValue()) : String.valueOf(d);
    }

    /** Absolute, existing directories (their real paths, not a filesystem's root), one per line, each once. */
    private static String paths(SettingSpec spec, String v) {
        List<String> out = new ArrayList<>();
        for (String line : v.split("\\R")) {
            String p = line.strip();
            if (p.isEmpty()) {
                continue;
            }
            Path path = Path.of(p);
            if (!path.isAbsolute()) {
                throw new IllegalArgumentException(spec.label() + "要写完整路径：" + p);
            }
            String real;
            try {
                real = path.toRealPath().toString();
            } catch (IOException e) {
                throw new IllegalArgumentException("这台服务器上没有目录 " + p);
            }
            if (!Files.isDirectory(path) || real.equals(path.getRoot().toString())) {
                throw new IllegalArgumentException(spec.label() + "要是一个具体的目录（不能是根目录）：" + p);
            }
            if (!out.contains(real)) {
                out.add(real);
            }
        }
        return out.isEmpty() ? null : String.join("\n", out);
    }
}
