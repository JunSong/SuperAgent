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
 *       Gemini / Grok / Qoder homes. Under the workspace it sat right where the agent works. An employee's conversations
 *       keep theirs under {@code <company>/people/<employee>/} (v0.4 §3: the session cache is kept per employee, and
 *       goes with them, {@link #dropEmployee}).</li>
 *   <li>A company's config dir for Claude Code and Codex ({@link #companyConfig}): their transcripts, logins and
 *       settings. Every company that doesn't run as the operator ({@link #runsAsOperator}) gets its own, so none reads another's conversations or the
 *       operator's own logins in {@code ~/.claude} / {@code ~/.codex}; the built-in company is the operator's.</li>
 * </ul>
 */
@Component
public class CliHomes {

    private static volatile Path root = Path.of("./data/cli-home").toAbsolutePath().normalize();
    /** Every company runs as the operator: a server one person uses alone (the single-machine install). */
    private static volatile boolean allCompanies;

    public CliHomes(@Value("${superagent.runtime.cli-home-dir:./data/cli-home}") String dir,
                    @Value("${superagent.provider.cli-login-all-companies:false}") boolean cliLoginAllCompanies) {
        root = Path.of(dir).toAbsolutePath().normalize();
        allCompanies = cliLoginAllCompanies;
    }

    /**
     * Whether the current company runs as the operator: with the machine's own CLI logins, config and keys. The
     * built-in company always does; any other only on a server set up for one person, since the logins are theirs.
     */
    public static boolean runsAsOperator() {
        return TenantContext.current().map(c -> runsAsOperator(c, allCompanies)).orElse(false);
    }

    static boolean runsAsOperator(String companyId, boolean allCompanies) {
        return Company.DEFAULT_ID.equals(companyId) || (allCompanies && companyId != null);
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
        return session(Path.of(request.workspaceDir()), request.sessionId(), name);
    }

    /** As above, by the conversation's workspace and id: what the machine running it knows. */
    public static Path session(Path workspace, String sessionId, String name) {
        if (!SAFE.matcher(name).matches() || !SAFE.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("not a CLI state directory: " + name + "/" + sessionId);
        }
        Path old = workspace.resolve(".superagent").resolve(name).resolve(sessionId);
        // Runs always have a company; only a unit test calling a runner directly doesn't: it keeps its own temp workspace.
        boolean here = TenantContext.current().isEmpty();
        String employee = here ? null : employeeOf(workspace, TenantContext.require());
        Path companyLevel = here ? old : company().resolve(name).resolve(sessionId);
        Path dir = employee == null ? companyLevel : company().resolve(PEOPLE).resolve(employee).resolve(name).resolve(sessionId);
        try {
            for (Path before : java.util.List.of(companyLevel, old)) { // where an earlier version kept it
                if (!dir.equals(before) && !Files.exists(dir) && Files.isDirectory(before)) {
                    Files.createDirectories(dir.getParent());
                    Files.move(before, dir, StandardCopyOption.ATOMIC_MOVE);
                }
            }
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare " + dir, e);
        }
        return dir.toAbsolutePath().normalize();
    }

    /**
     * Where a conversation's state directory for {@code name} is (not made): for reading what the CLI left there. Under
     * whichever employee's it is, when one's.
     */
    public static Path sessionDir(String name, String sessionId) {
        if (!SAFE.matcher(name).matches() || !SAFE.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("not a CLI state directory: " + name + "/" + sessionId);
        }
        Path people = company().resolve(PEOPLE);
        if (Files.isDirectory(people)) {
            try (var each = Files.newDirectoryStream(people)) {
                for (Path employee : each) {
                    Path dir = employee.resolve(name).resolve(sessionId);
                    if (Files.isDirectory(dir)) {
                        return dir.toAbsolutePath().normalize();
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot read " + people, e);
            }
        }
        return company().resolve(name).resolve(sessionId).toAbsolutePath().normalize();
    }

    private static final String PEOPLE = "people";
    private static final java.util.Set<String> AREAS = java.util.Set.of("chats", "tasks");

    /**
     * The employee whose workspace this is, by where it lies: {@code …/<company>/<employee>/chats|tasks/<id>} (v0.4 §3);
     * null for one of no one's ({@code …/<company>/chats|tasks/<id>}, or elsewhere).
     */
    static String employeeOf(Path workspace, String company) {
        Path w = workspace.toAbsolutePath().normalize();
        Path area = w.getParent();
        Path employee = area == null ? null : area.getParent();
        Path inCompany = employee == null ? null : employee.getParent();
        if (inCompany == null || inCompany.getFileName() == null || !AREAS.contains(area.getFileName().toString())
                || !company.equals(inCompany.getFileName().toString()) || !SAFE.matcher(employee.getFileName().toString()).matches()) {
            return null;
        }
        return employee.getFileName().toString();
    }

    /** v0.4 §6 {@code user.drop}: every CLI session cache of {@code employee}'s in {@code company} goes. */
    public static void dropEmployee(String company, String employee) throws IOException {
        if (!SAFE.matcher(company).matches() || !SAFE.matcher(employee).matches()) {
            throw new IllegalArgumentException("not an employee's directory: " + company + "/" + employee);
        }
        deleteTree(TenantPaths.of(root, company).resolve(PEOPLE).resolve(employee));
    }

    /** Removes {@code dir} and all in it, links not followed; nothing when it isn't there. */
    public static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(dir, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.deleteIfExists(d);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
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

    private static final java.util.regex.Pattern SAFE = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    /**
     * The machine's own config directory for {@code cli}, which a company running as the operator uses: where the CLI
     * looks by itself ({@code CODEX_HOME} / {@code CLAUDE_CONFIG_DIR} if the server was started with one, else
     * {@code ~/.<cli>}).
     */
    public static Path operatorConfig(String cli) {
        if (!SAFE.matcher(cli).matches()) {
            throw new IllegalArgumentException("not a CLI: " + cli);
        }
        String env = switch (cli) {
            case "codex" -> System.getenv("CODEX_HOME");
            case "claude" -> System.getenv("CLAUDE_CONFIG_DIR");
            default -> null;
        };
        return (env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"), "." + cli))
                .toAbsolutePath().normalize();
    }

    /** The company's own config dir for {@code cli} ({@code claude}, {@code codex}); null for the built-in company. */
    public static Path companyConfig(String cli) {
        if (TenantContext.current().isEmpty() || runsAsOperator()) {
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
