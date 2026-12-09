package com.superagent.platform.provider;

import com.superagent.core.chat.AgentEventSink;
import com.superagent.core.chat.AgentRunRequest;
import com.superagent.core.chat.AgentRunner;
import com.superagent.core.chat.AgentType;
import com.superagent.core.chat.Cancellation;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Asks a model one question and returns its answer: no tools, no conversation. For the system's own small
 * decisions, on the same key pool as everything else: straight to the model's API when the key allows it (a CLI
 * run would add its whole prompt and tool list, some 20K tokens), else through the CLI in a scratch directory.
 */
@Component
public class ModelCall {

    private final Map<AgentType, AgentRunner> runners = new EnumMap<>(AgentType.class);
    private final ProviderService providers;
    private final CredentialService credentials;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "model-call-timeout");
        t.setDaemon(true);
        return t;
    });

    private com.superagent.core.worker.CliMachines machines; // null: runs with no workspace use this server's temp directory

    /** Which machine a run with no workspace of its own goes to (absent: this server, as always). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMachines(com.superagent.core.worker.CliMachines machines) {
        this.machines = machines;
    }

    public ModelCall(List<AgentRunner> runners, ProviderService providers, CredentialService credentials) {
        runners.forEach(r -> this.runners.put(r.type(), r));
        this.providers = providers;
        this.credentials = credentials;
    }

    private com.superagent.core.usage.UsageRecorder usage; // null in tests: tokens aren't kept
    private ManagedRunFactory managedRuns;
    private com.superagent.core.gateway.ModelRunLeaseService modelRunLeases;
    private final ModelApi api = new ModelApi();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ModelCall.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private void book(com.superagent.core.usage.UsageContext context, com.superagent.core.usage.TokenUsage used) {
        if (usage == null || context == null || used == null || used.nothingUsed()) {
            return;
        }
        try {
            usage.record(context, JSON.writeValueAsString(List.of(used)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsageRecorder(com.superagent.core.usage.UsageRecorder usage) {
        this.usage = usage;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedRuns(ManagedRunFactory managedRuns) {
        this.managedRuns = managedRuns;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setModelRunLeases(com.superagent.core.gateway.ModelRunLeaseService modelRunLeases) {
        this.modelRunLeases = modelRunLeases;
    }

    /**
     * The answer, or an exception saying why there is none (no CLI for the model, an error, silence, a timeout).
     * {@code paying}: who the tokens go on (its cli is filled in here).
     */
    public String ask(String model, String prompt, long timeoutSeconds, com.superagent.core.usage.UsageContext paying) {
        AgentType type = providers.cliFor(model).map(AgentType::fromString).filter(runners::containsKey)
                .orElseThrow(() -> new IllegalStateException("No CLI can run " + model));
        com.superagent.core.chat.RunCredential credential = credentials.current(type.cliName(), model).credential();
        com.superagent.core.usage.UsageContext context = paying == null ? null : new com.superagent.core.usage.UsageContext(
                paying.user(), paying.source(), paying.agentId(), paying.taskId(), paying.sessionId(), type.cliName());
        if (ModelApi.reaches(type.cliName(), credential)) {
            try {
                ModelApi.Answer answer = api.ask(type.cliName(), model, prompt, credential, timeoutSeconds);
                book(context, answer.usage());
                if (!answer.text().isBlank()) {
                    return answer.text();
                }
            } catch (IOException e) {
                log.info("{}: direct API call failed, asking through the CLI instead: {}", model, e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(model + " was interrupted", e);
            }
        }
        com.superagent.runtime.workspace.Scratch scratch;
        try {
            // Where the payer's runs go: on their own computer, their CLI's own sign-in and default model.
            scratch = com.superagent.runtime.workspace.Scratch.openFor(machines, paying == null ? null : paying.user(),
                    paying == null ? null : paying.agentId(), type.cliName(), "ask-",
                    cli -> AgentRunner.onOwnSignIn(runners, cli));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        boolean own = scratch.ownComputer();
        if (own) {
            type = AgentType.fromString(scratch.cli());
        }
        StringBuilder text = new StringBuilder();
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        AgentEventSink sink = event -> {
            switch (event.type()) {
                case TEXT -> text.append(event.payload());
                case RESULT -> result.set(event.payload());
                case ERROR -> error.set(event.payload());
                default -> { /* no tools here */ }
            }
        };
        Cancellation cancellation = new Cancellation();
        var timeout = timer.schedule(cancellation::cancel, timeoutSeconds, TimeUnit.SECONDS);
        com.superagent.core.gateway.ManagedRun managed = null;
        try {
            String cli = type.cliName();
            com.superagent.core.chat.RunCredential runCredential = own ? null : credentials.current(cli, model).credential();
            if (managedRuns != null && !own) {
                String payer = paying == null || paying.user() == null || paying.user().isBlank()
                        ? ProviderInferenceProbe.SYSTEM_USER : paying.user();
                String turnId = paying != null && paying.taskId() != null && !paying.taskId().isBlank()
                        ? paying.taskId()
                        : "ask-" + UUID.randomUUID();
                managed = managedRuns.open(cli, turnId, payer, model);
                runCredential = managed.credential();
            }
            String managedRunId = managed != null && managed.managed() ? managed.credential().id() : null;
            com.superagent.core.usage.UsageContext recorded = paying == null ? null
                    : new com.superagent.core.usage.UsageContext(
                            paying.user(), paying.source(), paying.agentId(), paying.taskId(), paying.sessionId(),
                            type.cliName(), paying.messageId(), paying.step(), managedRunId);
            AgentRunRequest request = new AgentRunRequest(UUID.randomUUID().toString(), null, scratch.workspace(), prompt,
                    own ? null : model, List.of(), false, null, null, List.of(), null, runCredential);
            runners.get(type).run(own ? request.onLocalAccount() : request,
                    com.superagent.core.usage.UsageRecorder.tap(usage,
                            own && recorded != null ? recorded.onLocalAccount() : recorded, sink),
                    cancellation);
        } finally {
            if (managed != null) {
                managed.close(modelRunLeases);
            }
            timeout.cancel(false);
            scratch.close();
        }
        if (cancellation.isCancelled()) {
            throw new IllegalStateException(model + " didn't answer within " + timeoutSeconds + "s");
        }
        String out = result.get() != null ? result.get() : text.toString();
        if (out.isBlank()) {
            throw new IllegalStateException(error.get() != null ? error.get() : model + " gave no answer");
        }
        return out;
    }
}
