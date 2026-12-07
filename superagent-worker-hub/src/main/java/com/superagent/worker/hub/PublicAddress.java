package com.superagent.worker.hub;

import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.StagedFile;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * This control plane as another machine reaches it. A run's command, environment and staged files name the control
 * plane by its loopback address (the MCP endpoint: {@code http://127.0.0.1:<port>}), which on a
 * Worker would be the Worker itself; for a run going there, that address becomes the company's public one. Only this
 * server's own port is taken: a loopback URL of any other port (a user's dev server in a prompt) is left alone.
 */
final class PublicAddress {

    private PublicAddress() {
    }

    static Pattern loopback(int port) {
        return Pattern.compile("https?://(?:127\\.0\\.0\\.1|localhost|\\[::1\\]):" + port + "(?![0-9])");
    }

    /** {@code spec} with this server's loopback address replaced by {@code publicBase} (no trailing slash). */
    static LaunchSpec forWorker(LaunchSpec spec, int port, String publicBase) {
        Pattern p = loopback(port);
        List<String> argv = spec.argv().stream().map(a -> replace(p, a, publicBase)).toList();
        Map<String, String> env = new LinkedHashMap<>();
        spec.env().forEach((k, v) -> env.put(k, replace(p, v, publicBase)));
        List<StagedFile> files = spec.files().stream().map(f -> replace(p, f, publicBase)).toList();
        return new LaunchSpec(argv, spec.workdir(), env, spec.keepEnv(), spec.unsetEnv(), spec.inheritEnv(), spec.findCli(),
                spec.confined(), spec.writable(), spec.stdout(), spec.stdoutFile(), spec.stderr(), spec.tracked(),
                spec.timeout(), spec.company(), files, spec.worker(), spec.collect(), spec.key(), spec.companyKey());
    }

    static String replace(Pattern p, String text, String publicBase) {
        return text == null ? null : p.matcher(text).replaceAll(Matcher.quoteReplacement(publicBase));
    }

    /** A staged file's text (a config: JSON, TOML, YAML) with the address replaced; one that isn't text is left as it is. */
    private static StagedFile replace(Pattern p, StagedFile f, String publicBase) {
        byte[] bytes = f.content();
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return f;
        }
        String changed = replace(p, text, publicBase);
        return changed.equals(text) ? f : new StagedFile(f.path(), changed.getBytes(StandardCharsets.UTF_8));
    }
}
