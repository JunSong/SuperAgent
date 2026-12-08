package com.superagent.web.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.ApiPaths;
import com.superagent.api.task.HarnessDto;
import com.superagent.api.task.TaskDetailDto;
import com.superagent.api.task.TaskDto;
import com.superagent.api.task.TaskEventDto;
import com.superagent.api.task.TaskModelChoiceDto;
import com.superagent.api.timing.TaskTimingDto;
import com.superagent.api.timing.TurnTimingDto;
import com.superagent.api.usage.UsageDtos;
import com.superagent.cost.usage.TokenUsageService;
import com.superagent.task.TaskService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * One task's run, as a zip for analysis: a summary with its time and cost broken down, the timing and usage as CSV,
 * the flow record and the model choices. {@code scope=full} adds the whole event stream and the messages; the
 * default {@code summary} deliberately leaves their text out.
 *
 * <p>Only someone who may see the task can export it ({@link TaskService#detail} enforces that).
 */
@RestController
public class TaskExportController {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    /** A full export stops here; the manifest says so rather than producing an unbounded file. */
    private static final int MAX_EVENTS = 20_000;
    private static final int PAGE = 500;

    private final TaskService tasks;
    private final TokenUsageService usage;

    public TaskExportController(TaskService tasks, TokenUsageService usage) {
        this.tasks = tasks;
        this.usage = usage;
    }

    @GetMapping(ApiPaths.TASKS + "/{id}/export")
    public ResponseEntity<byte[]> export(@PathVariable String id,
                                         @RequestParam(defaultValue = "summary") String scope,
                                         Authentication auth) throws IOException {
        String user = auth.getName();
        TaskDetailDto detail = tasks.detail(id, user);
        TaskDto task = detail.task();
        TaskTimingDto timing = tasks.timing(id, user);
        List<TaskModelChoiceDto> choices = tasks.modelChoices(id, user);
        UsageDtos.Task used = usage.forTask(id);
        boolean full = "full".equalsIgnoreCase(scope);

        List<TaskEventDto> events = full ? allEvents(id, user) : List.of();
        boolean eventsTruncated = full && events.size() >= MAX_EVENTS;

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("schemaVersion", 1);
            manifest.put("taskId", id);
            manifest.put("title", task.title());
            manifest.put("exportedAt", Instant.now().toString());
            manifest.put("scope", full ? "full" : "summary");
            manifest.put("eventsIncluded", events.size());
            manifest.put("eventsTotal", detail.eventsTotal());
            manifest.put("eventsTruncated", eventsTruncated);
            put(zip, "manifest.json", pretty(manifest));
            put(zip, "task.json", pretty(task));
            put(zip, "timing.json", pretty(timing));
            put(zip, "harness.json", detail.harness() == null ? "null" : pretty(detail.harness()));
            put(zip, "model-choices.json", pretty(choices));
            put(zip, "usage.json", pretty(used));
            put(zip, "summary.md", summary(task, detail, timing, used));
            put(zip, "timing.csv", timingCsv(timing));
            put(zip, "usage.csv", usageCsv(used));
            if (full) {
                put(zip, "messages.json", pretty(detail.messages()));
                put(zip, "events.jsonl", eventsJsonl(events));
            }
        }

        String when = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").withZone(ZoneOffset.UTC).format(Instant.now());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"task-" + id + "-" + when + ".zip\"")
                .contentType(MediaType.parseMediaType("application/zip"))
                .body(bytes.toByteArray());
    }

    /** Every event, newest page by page, capped so one export cannot grow without bound. */
    private List<TaskEventDto> allEvents(String id, String user) {
        List<TaskEventDto> all = new ArrayList<>();
        long before = Long.MAX_VALUE;
        while (all.size() < MAX_EVENTS) {
            List<TaskEventDto> page = tasks.eventsBefore(id, user, before, PAGE);
            if (page.isEmpty()) {
                break;
            }
            all.addAll(0, page); // pages come newest-last; prepend to keep chronological order
            before = page.get(0).seq();
            if (page.size() < PAGE) {
                break;
            }
        }
        if (all.size() > MAX_EVENTS) {
            all = all.subList(all.size() - MAX_EVENTS, all.size());
        }
        return all;
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    private static String pretty(Object value) throws IOException {
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value);
    }

    private static String eventsJsonl(List<TaskEventDto> events) throws IOException {
        StringBuilder out = new StringBuilder();
        for (TaskEventDto e : events) {
            out.append(JSON.writeValueAsString(e)).append('\n');
        }
        return out.toString();
    }

    // --- the part a person reads first ---

    private static String summary(TaskDto t, TaskDetailDto detail, TaskTimingDto timing, UsageDtos.Task used) {
        long created = t.createdAt() == null ? 0 : t.createdAt().toEpochMilli();
        long end = timing.endedAt() == null ? created : timing.endedAt().toEpochMilli();
        long wall = created == 0 ? 0 : Math.max(0, end - created);

        long active = 0, waitStart = 0, waitUser = 0, waitSubtasks = 0, waitQueue = 0;
        long prep = 0, startup = 0, model = 0, tools = 0, output = 0, retry = 0, save = 0;
        int turns = 0;
        Map<String, Long> toolMs = new TreeMap<>();
        for (TaskTimingDto.Segment s : timing.segments()) {
            switch (s.kind()) {
                case TaskTimingDto.TURN -> {
                    active += s.ms();
                    turns++;
                    TurnTimingDto turn = s.turn();
                    if (turn != null) {
                        prep += turn.prepMs(); startup += turn.startupMs(); model += turn.modelMs();
                        tools += turn.toolsMs(); output += turn.outputMs(); retry += turn.retryMs(); save += turn.saveMs();
                        for (TurnTimingDto.Tool tool : turn.tools()) {
                            toolMs.merge(tool.name(), tool.ms(), Long::sum);
                        }
                    }
                }
                case TaskTimingDto.WAIT_START -> waitStart += s.ms();
                case TaskTimingDto.WAIT_USER -> waitUser += s.ms();
                case TaskTimingDto.WAIT_SUBTASKS -> waitSubtasks += s.ms();
                case TaskTimingDto.WAIT_QUEUE -> waitQueue += s.ms();
                default -> { /* RUNNING: the open turn is already counted as a turn */ }
            }
        }
        long waiting = waitStart + waitUser + waitSubtasks + waitQueue;

        UsageDtos.Total cost = used == null ? null : used.total();
        StringBuilder md = new StringBuilder();
        md.append("# Task ").append(t.title() == null ? t.id() : t.title()).append('\n').append('\n');
        md.append("| | |\n|---|---|\n");
        row(md, "Task", t.id());
        row(md, "Status", t.status());
        row(md, "Model", t.model() == null ? "—" : t.model());
        row(md, "Tier", t.tier() == null ? "—" : t.tier());
        row(md, "Source", t.source() == null ? "—" : t.source());
        row(md, "Created", t.createdAt() == null ? "—" : t.createdAt().toString());
        row(md, "Finished", t.finishedAt() == null ? "—" : t.finishedAt().toString());
        row(md, "Spend (task)", t.spend() == null ? "—" : "$" + t.spend());
        md.append('\n');

        md.append("## Time\n\n");
        md.append("- Wall time: **").append(dur(wall)).append("**\n");
        md.append("- Active (turns): **").append(dur(active)).append("** across ").append(turns).append(" turn(s)\n");
        md.append("- Waiting: **").append(dur(waiting)).append("**")
                .append(" (queue ").append(dur(waitStart + waitQueue))
                .append(", user ").append(dur(waitUser))
                .append(", subtasks ").append(dur(waitSubtasks)).append(")\n\n");
        md.append("| Stage | Time | Share of active |\n|---|---:|---:|\n");
        stage(md, "CLI startup", startup, active);
        stage(md, "Model", model, active);
        stage(md, "Tools", tools, active);
        stage(md, "Output", output, active);
        stage(md, "Retry", retry, active);
        stage(md, "Prep", prep, active);
        stage(md, "Save", save, active);
        md.append('\n');
        if (!toolMs.isEmpty()) {
            md.append("Slowest tools: ");
            md.append(toolMs.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .limit(5)
                    .map(e -> e.getKey() + " " + dur(e.getValue()))
                    .reduce((a, b) -> a + ", " + b).orElse(""));
            md.append("\n\n");
        }

        md.append("## Cost\n\n");
        if (cost == null) {
            md.append("No usage recorded.\n\n");
        } else {
            md.append("- Tokens: **").append(num(cost.total())).append("**")
                    .append(" (input ").append(num(cost.input()))
                    .append(", cache read ").append(num(cost.cacheRead()))
                    .append(", cache write ").append(num(cost.cacheWrite()))
                    .append(", output ").append(num(cost.output())).append(")\n");
            md.append("- Cost: **").append(cost.costUsd() == null ? "unknown" : "$" + money(cost.costUsd())).append("**")
                    .append(cost.costPartial() ? " (partly unknown)" : "").append('\n');
            md.append("- Runs: ").append(cost.runs()).append('\n');
            if (used.byModel() != null && !used.byModel().isEmpty()) {
                md.append("\n| Model | Tokens | Cost |\n|---|---:|---:|\n");
                for (UsageDtos.Total m : used.byModel()) {
                    md.append("| ").append(m.label() == null ? m.key() : m.label())
                            .append(" | ").append(num(m.total()))
                            .append(" | ").append(m.costUsd() == null ? "—" : "$" + money(m.costUsd())).append(" |\n");
                }
            }
            if (used.byStep() != null && !used.byStep().isEmpty()) {
                md.append("\n| Step | Tokens | Cost |\n|---|---:|---:|\n");
                for (UsageDtos.Total s : used.byStep()) {
                    md.append("| ").append(s.label() == null || s.label().isBlank() ? s.key() : s.label())
                            .append(" | ").append(num(s.total()))
                            .append(" | ").append(s.costUsd() == null ? "—" : "$" + money(s.costUsd())).append(" |\n");
                }
            }
            md.append('\n');
        }

        HarnessDto harness = detail.harness();
        if (harness != null && harness.steps() != null && !harness.steps().isEmpty()) {
            md.append("## Steps\n\n| Step | Status | Time |\n|---|---|---:|\n");
            for (HarnessDto.Step s : harness.steps()) {
                long ms = s.startedAt() == null || s.finishedAt() == null ? 0
                        : Math.max(0, Duration.between(s.startedAt(), s.finishedAt()).toMillis());
                md.append("| ").append(s.name()).append(" | ").append(s.status()).append(" | ")
                        .append(ms == 0 ? "—" : dur(ms)).append(" |\n");
            }
            md.append('\n');
        }

        md.append("## Signals\n\n");
        if (retry > 0) {
            md.append("- Retry time: ").append(dur(retry)).append(" — failed attempts were run again.\n");
        }
        if (active > 0 && startup * 100 / active >= 15) {
            md.append("- CLI startup is ").append(startup * 100 / active).append("% of active time.\n");
        }
        if (wall > 0 && waiting * 100 / wall >= 40) {
            md.append("- Most of the wall time was waiting (").append(waiting * 100 / wall).append("%).\n");
        }
        if (cost != null && cost.runs() > turns * 2) {
            md.append("- More model runs (").append(cost.runs()).append(") than turns (").append(turns)
                    .append("): retries or several models per turn.\n");
        }
        if (eventsTruncatedNote(detail)) {
            md.append("- The event stream is large; the detail page shows it in pages.\n");
        }
        md.append('\n');
        return md.toString();
    }

    private static boolean eventsTruncatedNote(TaskDetailDto detail) {
        return detail.eventsTotal() > 1_000;
    }

    private static void row(StringBuilder md, String key, String value) {
        md.append("| ").append(key).append(" | ").append(value == null ? "" : value.replace("|", "\\|")).append(" |\n");
    }

    private static void stage(StringBuilder md, String name, long ms, long active) {
        long pct = active <= 0 ? 0 : ms * 100 / active;
        md.append("| ").append(name).append(" | ").append(dur(ms)).append(" | ").append(pct).append("% |\n");
    }

    private static String dur(long ms) {
        if (ms <= 0) {
            return "0s";
        }
        long s = ms / 1000;
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long sec = s % 60;
        if (h > 0) {
            return h + "h " + m + "m " + sec + "s";
        }
        if (m > 0) {
            return m + "m " + sec + "s";
        }
        return ms < 1000 ? ms + "ms" : sec + "s";
    }

    private static String num(long n) {
        return String.format(Locale.ROOT, "%,d", n);
    }

    private static String money(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    // --- CSV, one row per segment / model call ---

    private static String timingCsv(TaskTimingDto timing) {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"kind", "started_at", "ms", "message_id", "label", "prep_ms", "startup_ms", "model_ms",
                "tools_ms", "output_ms", "retry_ms", "save_ms", "attempts"});
        if (timing.segments() != null) {
            for (TaskTimingDto.Segment s : timing.segments()) {
                TurnTimingDto t = s.turn();
                rows.add(new String[]{s.kind(), s.startedAt() == null ? "" : s.startedAt().toString(),
                        Long.toString(s.ms()),
                        t == null ? "" : t.messageId(), t == null ? "" : t.label(),
                        t == null ? "" : Long.toString(t.prepMs()),
                        t == null ? "" : Long.toString(t.startupMs()),
                        t == null ? "" : Long.toString(t.modelMs()),
                        t == null ? "" : Long.toString(t.toolsMs()),
                        t == null ? "" : Long.toString(t.outputMs()),
                        t == null ? "" : Long.toString(t.retryMs()),
                        t == null ? "" : Long.toString(t.saveMs()),
                        t == null ? "" : Integer.toString(t.attempts())});
            }
        }
        return csv(rows);
    }

    private static String usageCsv(UsageDtos.Task used) {
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"at", "model", "cli", "step", "input", "cache_read", "cache_write", "output", "reasoning",
                "total", "cost_usd", "duration_ms", "requests", "tool_calls", "outcome"});
        if (used != null && used.rows() != null) {
            for (UsageDtos.Row r : used.rows()) {
                rows.add(new String[]{r.at() == null ? "" : r.at().toString(), r.model(), r.cli(), r.step(),
                        Long.toString(r.input()), Long.toString(r.cacheRead()), Long.toString(r.cacheWrite()),
                        Long.toString(r.output()), Long.toString(r.reasoning()), Long.toString(r.total()),
                        r.costUsd() == null ? "" : Double.toString(r.costUsd()), Long.toString(r.durationMs()),
                        Integer.toString(r.requests()), Integer.toString(r.toolCalls()), r.outcome()});
            }
        }
        return csv(rows);
    }

    static String csv(List<String[]> rows) {
        StringBuilder out = new StringBuilder();
        for (String[] row : rows) {
            for (int i = 0; i < row.length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(cell(row[i]));
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static String cell(String value) {
        if (value == null) {
            return "";
        }
        if (value.indexOf(',') >= 0 || value.indexOf('"') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            return '"' + value.replace("\"", "\"\"") + '"';
        }
        return value;
    }
}
