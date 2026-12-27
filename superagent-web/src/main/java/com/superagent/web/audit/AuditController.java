package com.superagent.web.audit;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.audit.AuditEventDto;
import com.superagent.api.audit.AuditPageDto;
import com.superagent.core.audit.AuditEvent;
import com.superagent.core.audit.AuditEventStore;
import com.superagent.platform.settings.AuditService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * The company's audit trail. Administrators list everything; a member sees only their own sign-ins, both here and
 * when they call the endpoint directly.
 */
@RestController
public class AuditController {

    private static final String LOGIN_ACTION = "auth.login";
    private static final int MAX_EXPORT = 10_000;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AuditService audit;

    public AuditController(AuditService audit) {
        this.audit = audit;
    }

    @GetMapping(ApiPaths.AUDIT)
    public ApiResponse<AuditPageDto> list(
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to view audit records");
        }
        boolean admin = isAdmin(authentication);
        String me = authentication == null ? null : authentication.getName();
        List<String> actions = action == null || action.isBlank() ? List.of()
                : Arrays.stream(action.split(",")).map(String::strip).filter(a -> !a.isEmpty()).toList();
        if (!admin) {
            // A member sees their own sign-ins only: whatever they ask for is narrowed to that.
            actions = List.of(LOGIN_ACTION);
        }
        AuditEventStore.AuditPage result = audit.list(actions, admin ? blankToNull(actor) : me,
                instant(from), instant(to), page, size);
        return ApiResponse.ok(new AuditPageDto(result.items().stream().map(AuditController::dto).toList(),
                result.total(), result.page(), result.size()));
    }

    /** The same list as a download: CSV by default, JSON with {@code format=json}; same narrowing for members. */
    @GetMapping(ApiPaths.AUDIT + "/export")
    public ResponseEntity<String> export(
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "csv") String format,
            @RequestParam(defaultValue = "1000") int limit,
            Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication.getName() == null || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to view audit records");
        }
        boolean admin = isAdmin(authentication);
        String me = authentication.getName();
        List<String> actions = action == null || action.isBlank() ? List.of()
                : Arrays.stream(action.split(",")).map(String::strip).filter(a -> !a.isEmpty()).toList();
        if (!admin) {
            actions = List.of(LOGIN_ACTION);
        }
        List<AuditEvent> events = audit.export(actions, admin ? blankToNull(actor) : me,
                instant(from), instant(to), Math.min(Math.max(1, limit), MAX_EXPORT));
        boolean json = "json".equalsIgnoreCase(format);
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"audit." + (json ? "json" : "csv") + "\"")
                .contentType(MediaType.parseMediaType((json ? "application/json" : "text/csv") + "; charset=UTF-8"))
                .body(json ? json(events) : csv(events));
    }

    private static String json(List<AuditEvent> events) {
        try {
            return JSON.writeValueAsString(events.stream().map(AuditController::dto).toList());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not write the audit export", e);
        }
    }

    private static String csv(List<AuditEvent> events) {
        StringBuilder sb = new StringBuilder("time,actor,actor_name,action,target_type,target_id,target_name,"
                + "result,ip,detail\n");
        for (AuditEvent e : events) {
            sb.append(cell(e.createdAt())).append(',').append(cell(e.actor())).append(',')
                    .append(cell(e.actorName())).append(',').append(cell(e.action())).append(',')
                    .append(cell(e.targetType())).append(',').append(cell(e.targetId())).append(',')
                    .append(cell(e.targetName())).append(',').append(cell(e.result())).append(',')
                    .append(cell(e.ip())).append(',').append(cell(e.detail())).append('\n');
        }
        return sb.toString();
    }

    /** One CSV cell: always quoted, inner quotes doubled; a formula-looking value is neutralised with a leading quote. */
    private static String cell(Object value) {
        String s = value == null ? "" : String.valueOf(value);
        if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static AuditEventDto dto(AuditEvent e) {
        return new AuditEventDto(e.id(), e.actor(), e.actorName(), e.action(), e.targetType(), e.targetId(),
                e.targetName(), e.result(), e.ip(), e.detail(), e.createdAt(), e.agentId());
    }

    private static boolean isAdmin(Authentication authentication) {
        return authentication != null && authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).anyMatch("ROLE_ADMIN"::equals);
    }

    private static Instant instant(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(iso.strip());
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Time must be an ISO instant");
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
