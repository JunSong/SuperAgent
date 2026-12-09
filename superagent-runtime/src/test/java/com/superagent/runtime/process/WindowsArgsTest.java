package com.superagent.runtime.process;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class WindowsArgsTest {

    @Test
    void aPromptWithQuotedWordsReachesTheProgramWhole() {
        List<String> tricky = List.of("内容是一行：\"SuperAgent 自建 GitLab 链路测试\"。\n第 3 轮",
                "say \"hi\" and \\\"bye\\\"", "ends in a quote\"", "C:\\dir with space\\\"x\"", "\"");
        for (String arg : tricky) {
            assertThat(parse(WindowsArgs.quote(arg))).as(arg).containsExactly(arg);
        }
        // Without a double quote Java's own quoting is right: left as it is (a trailing backslash included).
        assertThat(WindowsArgs.quote("C:\\Program Files\\")).isEqualTo("C:\\Program Files\\");
        assertThat(WindowsArgs.quote(List.of("claude.exe", "-p", "a \"b c\""))).containsExactly("claude.exe", "-p", "\"a \\\"b c\\\"\"");
        assertThat(WindowsArgs.quote(List.of("x.CMD", "a \"b c\""))).containsExactly("x.CMD", "a \"b c\""); // cmd.exe's rules
    }

    /** How the Microsoft C runtime splits a command line (the rules after 2008), for one already-quoted argument. */
    private static List<String> parse(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false, any = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                int n = 0;
                while (i < line.length() && line.charAt(i) == '\\') { n++; i++; }
                if (i < line.length() && line.charAt(i) == '"') {
                    cur.append("\\".repeat(n / 2));
                    if (n % 2 == 1) cur.append('"'); else { quoted = !quoted; }
                } else {
                    cur.append("\\".repeat(n));
                    i--;
                }
                any = true;
            } else if (c == '"') {
                quoted = !quoted;
                any = true;
            } else if ((c == ' ' || c == '\t') && !quoted) {
                if (any) { out.add(cur.toString()); cur.setLength(0); any = false; }
            } else {
                cur.append(c);
                any = true;
            }
        }
        if (any) out.add(cur.toString());
        return out;
    }
}
