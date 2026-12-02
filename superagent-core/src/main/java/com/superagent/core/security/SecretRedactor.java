package com.superagent.core.security;

import com.superagent.core.chat.AgentEvent;
import com.superagent.core.chat.AgentEventType;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Masks secrets in what a run prints before it is shown or stored: whatever a shell command dumped (an {@code env},
 * a config file) lands in the conversation for good and is seen by everyone on it. Catches the run's own keys
 * exactly, the usual key formats, and the value of any {@code NAME=value} whose name says it's a secret.
 * A safety net only: it can't recognise every secret, so the server's real ones are kept away from runs entirely
 * ({@link ChildEnvironment}).
 */
public final class SecretRedactor {

    public static final String MASK = "***";

    private static final List<Pattern> FORMATS = List.of(
            Pattern.compile("sk-(?:ant-|proj-)?[A-Za-z0-9_\\-]{16,}"),                 // Anthropic, OpenAI, DeepSeek, …
            Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),                           // AWS access key ids
            Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{30,}\\b"),                           // GitHub tokens
            Pattern.compile("\\bglpat-[A-Za-z0-9_\\-]{20,}\\b"),                           // GitLab tokens
            Pattern.compile("\\bxox[abprs]-[A-Za-z0-9\\-]{10,}\\b"),                       // Slack tokens
            Pattern.compile("\\bAIza[0-9A-Za-z_\\-]{35}\\b"),                               // Google API keys
            Pattern.compile("\\beyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}"), // JWTs
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"));

    /** {@code NAME=value}, {@code NAME: value}, {@code "name": "value"} where the name says it holds a secret. */
    private static final Pattern NAMED = Pattern.compile(
            "(?i)(\"?[A-Za-z0-9_.\\-]*(?:api[_-]?key|secret|token|password|passwd|credential|private[_-]?key|auth)"
                    + "[A-Za-z0-9_.\\-]*\"?\\s*[:=]\\s*\"?)([A-Za-z0-9_\\-./+=]{8,})");

    /** {@code Authorization: Bearer xxx} and the like. */
    private static final Pattern BEARER = Pattern.compile("(?i)(\\b(?:bearer|basic)\\s+)([A-Za-z0-9._~+/=\\-]{12,})");

    private final Set<String> known = new CopyOnWriteArraySet<>();

    /** A redactor that also masks these exact values (the run's own keys). */
    public SecretRedactor(Collection<String> knownSecrets) {
        if (knownSecrets != null) {
            knownSecrets.forEach(this::add);
        }
    }

    public SecretRedactor() {
        this(null);
    }

    /** Another exact value to mask from now on (e.g. the key of an endpoint the run moved to). */
    public void add(String secret) {
        if (secret != null && secret.strip().length() >= 8) {
            known.add(secret.strip());
        }
    }

    public String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = text;
        for (String s : known) {
            out = out.replace(s, MASK);
        }
        for (Pattern p : FORMATS) {
            out = p.matcher(out).replaceAll(MASK);
        }
        // Only a value that looks generated (letters and digits mixed), so "token: required" or prose stays readable.
        out = NAMED.matcher(out).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + (looksSecret(m.group(2)) ? MASK : m.group(2))));
        return BEARER.matcher(out).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + MASK));
    }

    private static boolean looksSecret(String v) {
        return v.chars().anyMatch(Character::isDigit) && v.chars().anyMatch(Character::isLetter);
    }

    /** Payloads that are what the model or a tool printed; usage and session bookkeeping are left as they are. */
    private static final Set<AgentEventType> TEXTUAL = java.util.EnumSet.of(AgentEventType.TEXT, AgentEventType.THINKING,
            AgentEventType.TOOL_USE, AgentEventType.TOOL_RESULT, AgentEventType.RESULT, AgentEventType.ERROR);

    /** The event with its payload masked (the same event when nothing changed). */
    public AgentEvent redact(AgentEvent e) {
        if (e == null || e.payload() == null || !TEXTUAL.contains(e.type())) {
            return e;
        }
        String masked = redact(e.payload());
        return masked.equals(e.payload()) ? e
                : new AgentEvent(e.sessionId(), e.messageId(), e.seq(), e.type(), masked, e.createdAt());
    }

    /** A sink that masks each event before passing it on. */
    public com.superagent.core.chat.AgentEventSink wrap(com.superagent.core.chat.AgentEventSink next) {
        return e -> next.emit(redact(e));
    }

    /** Adds a run credential's key (null-safe). */
    public void add(com.superagent.core.chat.RunCredential credential) {
        if (credential != null) {
            add(credential.apiKey());
        }
    }
}
