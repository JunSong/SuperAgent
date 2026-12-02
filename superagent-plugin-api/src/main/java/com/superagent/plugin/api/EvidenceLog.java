package com.superagent.plugin.api;


import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An investigation's evidence log as the author writes it: entries {@code ### E3 | 代码 | path:line}, {@code | 命令 | cmd}
 * (with 输出), {@code | 数字 | figure} (with 环境) and {@code | 文档 | title | version | link}. Parsed and checked by the
 * platform: a log with nothing in it, or an entry that points at nothing, never reaches the outline.
 */
public final class EvidenceLog {

    public static final List<String> TYPES = List.of("代码", "命令", "数字", "文档");
    private static final Pattern HEAD = Pattern.compile("^#{2,4}\\s+(E\\d+)\\s*[|｜]\\s*(代码|命令|数字|文档)\\s*[|｜]\\s*(.+?)\\s*$");

    private EvidenceLog() {
    }

    public static List<Evidence> parse(String text) {
        List<Evidence> out = new ArrayList<>();
        String id = null, type = null, key = null;
        StringBuilder body = new StringBuilder();
        for (String line : (text == null ? "" : text).lines().toList()) {
            Matcher m = HEAD.matcher(line.strip());
            boolean other = line.stripLeading().startsWith("## ") && !m.matches();
            if (m.matches() || other) {
                if (id != null) {
                    out.add(new Evidence(id, type, key, body.toString().strip()));
                }
                id = m.matches() ? m.group(1) : null;
                type = m.matches() ? m.group(2) : null;
                key = m.matches() ? m.group(3) : null;
                body.setLength(0);
            } else if (id != null) {
                body.append(line).append('\n');
            }
        }
        if (id != null) {
            out.add(new Evidence(id, type, key, body.toString().strip()));
        }
        return out;
    }

    /** All the log's text, for tracing numbers and for the verifier. */
    public static String pool(List<Evidence> log) {
        StringBuilder sb = new StringBuilder();
        for (Evidence e : log) {
            sb.append(e.id()).append(' ').append(e.key()).append('\n').append(e.body()).append('\n');
        }
        return sb.toString();
    }

    /** The log as the reviewers and the author read it. */
    public static String render(List<Evidence> log) {
        StringBuilder sb = new StringBuilder();
        for (Evidence e : log) {
            sb.append("### ").append(e.id()).append(" | ").append(e.type()).append(" | ").append(e.key()).append('\n')
                    .append(e.body()).append("\n\n");
        }
        return sb.toString().strip();
    }
}
