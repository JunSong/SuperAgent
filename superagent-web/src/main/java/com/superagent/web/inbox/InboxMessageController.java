package com.superagent.web.inbox;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.inbox.InboxMessageDto;
import com.superagent.api.inbox.InboxMessagePageDto;
import com.superagent.core.error.ForbiddenException;
import com.superagent.core.inbox.InboxEvent;
import com.superagent.core.inbox.InboxMessagePage;
import com.superagent.event.InboxMessageService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * Received messages for the audit module: a paged list and its CSV export. Message content is the company's, so
 * both are administrators only.
 */
@RestController
public class InboxMessageController {

    private final InboxMessageService messages;

    public InboxMessageController(InboxMessageService messages) {
        this.messages = messages;
    }

    @GetMapping(ApiPaths.ADMIN_INBOX_MESSAGES)
    public ApiResponse<InboxMessagePageDto> list(@RequestParam(required = false) String from,
                                                 @RequestParam(required = false) String to,
                                                 @RequestParam(required = false) String owner,
                                                 @RequestParam(defaultValue = "1") int page,
                                                 @RequestParam(defaultValue = "20") int size,
                                                 Authentication auth) {
        requireAdmin(auth);
        InboxMessagePage result = messages.page(instant(from), instant(to), blank(owner), page, size);
        return ApiResponse.ok(new InboxMessagePageDto(result.items().stream().map(InboxMessageController::dto).toList(),
                result.total(), result.page(), result.size()));
    }

    @GetMapping(ApiPaths.ADMIN_INBOX_MESSAGES + "/export")
    public ResponseEntity<String> export(@RequestParam(required = false) String from,
                                         @RequestParam(required = false) String to,
                                         @RequestParam(required = false) String owner,
                                         @RequestParam(defaultValue = "5000") int limit,
                                         Authentication auth) {
        String actor = requireAdmin(auth);
        String csv = messages.exportCsv(instant(from), instant(to), blank(owner), limit, actor);
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"inbox-messages.csv\"")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(csv);
    }

    private static InboxMessageDto dto(InboxEvent e) {
        return new InboxMessageDto(e.id(), e.owner(), e.source(), e.chatName(), e.chatType(), e.senderName(),
                e.text(), e.projectId(), e.occurredAt(), e.receivedAt());
    }

    private static String requireAdmin(Authentication auth) {
        boolean admin = auth != null && auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority).anyMatch("ROLE_ADMIN"::equals);
        if (!admin) {
            throw new ForbiddenException("只有管理员可以查看或导出收到的消息");
        }
        return auth.getName();
    }

    private static Instant instant(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(iso.strip());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("时间要写成 ISO-8601，例如 2026-01-31T00:00:00Z");
        }
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
