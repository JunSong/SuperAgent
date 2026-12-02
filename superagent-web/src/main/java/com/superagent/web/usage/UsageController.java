package com.superagent.web.usage;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.usage.UsageDtos;
import com.superagent.cost.usage.TokenUsageService;
import com.superagent.task.TaskService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/** Token usage: a task's, the caller's own, and (admins) everyone's. */
@RestController
public class UsageController {

    private final TokenUsageService usage;
    private final TaskService tasks;
    private final com.superagent.agent.AgentService agents;

    public UsageController(TokenUsageService usage, TaskService tasks, com.superagent.agent.AgentService agents) {
        this.usage = usage;
        this.tasks = tasks;
        this.agents = agents;
    }

    /** What these replies in an agent's chat cost; anyone who can see the agent sees what its replies cost. */
    // A POST: a long conversation's reply ids don't fit in a URL (Tomcat refuses headers over 8 KB).
    @org.springframework.web.bind.annotation.PostMapping(ApiPaths.AGENTS + "/{id}/usage")
    public ApiResponse<java.util.List<UsageDtos.Turn>> replies(@PathVariable String id,
                                                               @org.springframework.web.bind.annotation.RequestBody java.util.List<String> messages,
                                                               Authentication auth) {
        agents.requireViewer(id, auth.getName());
        java.util.List<String> ids = messages.stream().filter(java.util.Objects::nonNull).map(String::strip)
                .filter(s -> !s.isEmpty()).distinct().limit(500).toList();
        return ApiResponse.ok(usage.forReplies(id, ids));
    }

    @GetMapping(ApiPaths.TASKS + "/{id}/usage")
    public ApiResponse<UsageDtos.Task> task(@PathVariable String id, Authentication auth) {
        tasks.status(id, auth.getName()); // only the task's own creator: anyone else gets "not found"
        return ApiResponse.ok(usage.forTask(id));
    }

    /** {@code period}: "month" (this calendar month) or a number of days, today included. */
    @GetMapping(ApiPaths.USAGE)
    public ApiResponse<UsageDtos.Summary> mine(@RequestParam(defaultValue = "month") String period,
                                              @RequestParam(required = false) String tz, Authentication auth) {
        return ApiResponse.ok(summary(auth.getName(), period, tz));
    }

    @GetMapping(ApiPaths.ADMIN_USAGE)
    public ApiResponse<UsageDtos.Summary> everyone(@RequestParam(defaultValue = "month") String period,
                                                  @RequestParam(required = false) String tz) {
        return ApiResponse.ok(summary(null, period, tz));
    }

    /** Every person in the company by what they spent in the period, a page at a time (admins). */
    @GetMapping(ApiPaths.ADMIN_USAGE + "/people")
    public ApiResponse<UsageDtos.PeoplePage> people(@RequestParam(defaultValue = "month") String period,
                                                    @RequestParam(required = false) String tz,
                                                    @RequestParam(defaultValue = "1") int page,
                                                    @RequestParam(defaultValue = "20") int size) {
        ZoneId zone = zone(tz);
        return ApiResponse.ok(usage.people(start(period, zone), Instant.now().plus(1, ChronoUnit.MINUTES), page, size));
    }

    /** Every model by what was spent on it in the period, a page at a time (admins). */
    @GetMapping(ApiPaths.ADMIN_USAGE + "/models")
    public ApiResponse<UsageDtos.ModelsPage> models(@RequestParam(defaultValue = "month") String period,
                                                    @RequestParam(required = false) String tz,
                                                    @RequestParam(defaultValue = "1") int page,
                                                    @RequestParam(defaultValue = "20") int size) {
        ZoneId zone = zone(tz);
        return ApiResponse.ok(usage.models(start(period, zone), Instant.now().plus(1, ChronoUnit.MINUTES), page, size));
    }

    /** Every record of the period as CSV: the caller's own. */
    @GetMapping(ApiPaths.USAGE + "/export")
    public org.springframework.http.ResponseEntity<byte[]> exportMine(@RequestParam(defaultValue = "month") String period,
                                                                      @RequestParam(required = false) String tz, Authentication auth) {
        return csv(auth.getName(), period, tz);
    }

    /** …everyone's (admins). */
    @GetMapping(ApiPaths.ADMIN_USAGE + "/export")
    public org.springframework.http.ResponseEntity<byte[]> exportAll(@RequestParam(defaultValue = "month") String period,
                                                                     @RequestParam(required = false) String tz) {
        return csv(null, period, tz);
    }

    private org.springframework.http.ResponseEntity<byte[]> csv(String user, String period, String tz) {
        ZoneId zone = zone(tz);
        Instant from = start(period, zone);
        String body = usage.exportCsv(user, from, Instant.now().plus(1, ChronoUnit.MINUTES), zone);
        String name = "usage-" + LocalDate.now(zone) + ".csv";
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .contentType(org.springframework.http.MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static ZoneId zone(String tz) {
        try {
            return tz == null || tz.isBlank() ? ZoneId.systemDefault() : ZoneId.of(tz);
        } catch (RuntimeException e) {
            return ZoneId.systemDefault();
        }
    }

    /** In the viewer's time zone: this month from its first day, or the last N whole days, today included. */
    private static Instant start(String period, ZoneId zone) {
        LocalDate today = LocalDate.now(zone);
        LocalDate start;
        if ("month".equals(period)) {
            start = today.withDayOfMonth(1);
        } else {
            int days;
            try {
                days = Integer.parseInt(period);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("period is \"month\" or a number of days: " + period);
            }
            start = today.minusDays(Math.max(1, Math.min(days, 366)) - 1L);
        }
        return start.atStartOfDay(zone).toInstant();
    }

    private UsageDtos.Summary summary(String user, String period, String tz) {
        ZoneId zone = zone(tz);
        return usage.summary(user, start(period, zone), Instant.now().plus(1, ChronoUnit.MINUTES), zone);
    }
}
