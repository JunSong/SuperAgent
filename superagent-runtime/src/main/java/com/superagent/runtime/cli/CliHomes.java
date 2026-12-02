package com.superagent.runtime.cli;

import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.tenant.TenantPaths;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Where the CLIs keep their own state, outside every workspace: {@code <root>/<company>/<cli>/…}.
 * <ul>
 *   <li>A conversation's state ({@link #session}): Kimi's and MiniMax's per-run config (which holds the key), the
 *       Gemini / Grok / Qoder homes. Under the workspace it sat right where the agent works.</li>
 *   <li>A company's config dir for Claude Code and Codex ({@link #companyConfig}): their transcripts, logins and
 *       settings. Every company but the built-in one gets its own, so none reads another's conversations or the
 *       operator's own logins in {@code ~/.claude} / {@code ~/.codex}; the built-in company is the operator's.</li>
 * </ul>
 */
@Component
public class CliHomes {

    private static volatile Path root = Path.of("./data/cli-home").toAbsolutePath().normalize();

    public CliHomes(@Value("${superagent.runtime.cli-home-dir:./data/cli-home}") String dir) {
        root = Path.of(dir).toAbsolutePath().normalize();
    }

    /** Tests point it at a temp dir. */
    static void setRoot(Path dir) {
        root = dir.toAbsolutePath().normalize();
    }

    private static Path company() {
        return TenantPaths.of(root, TenantContext.require());
    }

    /**
     * This conversation's own directory for {@code name} (e.g. {@code kimi-home}), created if new. One that an earlier
     * version kept under the workspace ({@code <workspace>/.superagent/<name>/<session>}) is moved here, so a resumed
     * conversation still finds its history.
     */
    public static Path session(AgentRunRequest request, String name) {
        Path old = Path.of(request.workspaceDir(), ".superagent", name, request.sessionId());
        // Runs always have a company; only a unit test calling a runner directly doesn't: it keeps its own temp workspace.
        Path dir = TenantContext.current().isEmpty() ? old : company().resolve(name).resolve(request.sessionId());
        try {
            if (!dir.equals(old) && !Files.exists(dir) && Files.isDirectory(old)) {
                Files.createDirectories(dir.getParent());
                Files.move(old, dir, StandardCopyOption.ATOMIC_MOVE);
            }
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare " + dir, e);
        }
        return dir.toAbsolutePath().normalize();
    }

    /** The current company's directory here ({@code sub} under it, or itself when null), created if new. */
    public static Path companyDir(String sub) {
        Path dir = sub == null ? company() : company().resolve(sub);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare " + dir, e);
        }
        return dir.toAbsolutePath().normalize();
    }

    /**
     * A temp file for one run (its settings, MCP config — often holding a key): in the company's own directory, not the
     * system temp dir every company's runs share; the system temp dir only outside a company (unit tests).
     */
    public static Path tempFile(String prefix, String suffix) throws IOException {
        if (TenantContext.current().isEmpty()) {
            return Files.createTempFile(prefix, suffix);
        }
        return Files.createTempFile(companyDir("tmp"), prefix, suffix);
    }

    /** The company's own config dir for {@code cli} ({@code claude}, {@code codex}); null for the built-in company. */
    public static Path companyConfig(String cli) {
        if (TenantContext.current().map(Company.DEFAULT_ID::equals).orElse(true)) {
            return null; // the operator's company runs as the operator: the machine's own config
        }
        Path dir = company().resolve(cli + "-config");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare " + dir, e);
        }
        return dir.toAbsolutePath().normalize();
    }
}
