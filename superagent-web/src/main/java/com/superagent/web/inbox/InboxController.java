package com.superagent.web.inbox;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.inbox.InboxEventDto;
import com.superagent.api.inbox.InboxSummaryDto;
import com.superagent.api.inbox.InboxTodoDto;
import com.superagent.event.UserInboxService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** The signed-in user's outside messages and the to-dos made from them; the owner is always the authenticated user. */
@RestController
public class InboxController {

    private final UserInboxService inbox;
    /** The daily overview; null only in a test that builds this controller alone. */
    private final com.superagent.event.InboxDigestService digest;
    /** What the person's own corrections suggest changing; null only in a test. */
    private final com.superagent.event.InboxRuleSuggestions suggestions;

    public InboxController(UserInboxService inbox, com.superagent.event.InboxDigestService digest,
                           com.superagent.event.InboxRuleSuggestions suggestions) {
        this.inbox = inbox;
        this.digest = digest;
        this.suggestions = suggestions;
    }

    /** Who can read a project; null in a test that builds this controller alone. */
    private com.superagent.core.project.ProjectAccess projects;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProjects(com.superagent.core.project.ProjectAccess projects) {
        this.projects = projects;
    }

    /** The project inbox: what the group chats bound to this project sent in, newest first. Members and visible departments. */
    @GetMapping(ApiPaths.PROJECTS + "/{id}/inbox")
    public ApiResponse<List<InboxEventDto>> projectInbox(@PathVariable String id,
                                                         @RequestParam(defaultValue = "200") int limit,
                                                         Authentication auth) {
        if (projects == null || !projects.visible(id, auth.getName())) {
            throw new com.superagent.core.error.NotFoundException("项目不存在：" + id);
        }
        return ApiResponse.ok(inbox.projectEvents(id, limit));
    }

    /** What a once-a-day read would say: routine messages by conversation, unhandled urgent ones, open to-dos. */
    @GetMapping(ApiPaths.INBOX + "/digest")
    public ApiResponse<com.superagent.api.inbox.InboxDigestDto> digest(Authentication auth) {
        return ApiResponse.ok(digest.compose(auth.getName()));
    }

    /** Rules worth considering from the owner's corrections (e.g. a source they keep filing away as noise). */
    @GetMapping(ApiPaths.INBOX + "/rule-suggestions")
    public ApiResponse<List<com.superagent.api.inbox.RuleSuggestionDto>> suggestions(Authentication auth) {
        return ApiResponse.ok(suggestions.list(auth.getName()));
    }

    /** This week's corrections and the rules worth considering, the same text a weekly push would send. */
    @GetMapping(ApiPaths.INBOX + "/rule-suggestions/weekly")
    public ApiResponse<com.superagent.api.inbox.RuleSuggestionWeeklyDto> weeklySuggestions(Authentication auth) {
        return ApiResponse.ok(suggestions.weekly(auth.getName()));
    }

    /** A digest item the person wants to act on: becomes a to-do of theirs, with the message attached. */
    @PostMapping(ApiPaths.INBOX + "/digest/items/{id}/todo")
    public ApiResponse<InboxTodoDto> digestItemToTodo(@PathVariable String id,
                                                       @RequestBody(required = false) Map<String, String> body,
                                                       Authentication auth) {
        return ApiResponse.ok(inbox.eventToTodo(auth.getName(), id, body == null ? null : body.get("title")));
    }

    /** A digest item that isn't for them: filed away as ignored. */
    @PostMapping(ApiPaths.INBOX + "/digest/items/{id}/ignore")
    public ApiResponse<InboxEventDto> digestItemIgnore(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(inbox.ignoreEvent(auth.getName(), id));
    }

    /** A short answer typed in the digest, sent back into the conversation the message came from. */
    @PostMapping(ApiPaths.INBOX + "/digest/items/{id}/reply")
    public ApiResponse<com.superagent.event.InboxDigestService.Reply> digestItemReply(
            @PathVariable String id, @RequestBody(required = false) Map<String, String> body, Authentication auth) {
        return ApiResponse.ok(digest.reply(auth.getName(), id, body == null ? null : body.get("text")));
    }

    @GetMapping(ApiPaths.INBOX + "/summary")
    public ApiResponse<InboxSummaryDto> summary(Authentication auth) {
        return ApiResponse.ok(inbox.summary(auth.getName()));
    }

    @GetMapping(ApiPaths.INBOX + "/events")
    public ApiResponse<List<InboxEventDto>> events(@RequestParam(defaultValue = "200") int limit, Authentication auth) {
        return ApiResponse.ok(inbox.events(auth.getName(), limit));
    }

    @GetMapping(ApiPaths.INBOX + "/todos")
    public ApiResponse<List<InboxTodoDto>> todos(Authentication auth) {
        return ApiResponse.ok(inbox.todos(auth.getName()));
    }

    /** Channel notifications the owner received: sent, read (when the channel reports it), or failed with a reason. */
    @GetMapping(ApiPaths.INBOX + "/notifications")
    public ApiResponse<List<com.superagent.api.inbox.NotificationDto>> notifications(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String channel,
            Authentication auth) {
        return ApiResponse.ok(inbox.notifications(auth.getName(), limit, status, channel));
    }

    @PostMapping(ApiPaths.INBOX + "/todos")
    public ApiResponse<InboxTodoDto> add(@RequestBody Map<String, String> body, Authentication auth) {
        return ApiResponse.ok(inbox.addTodo(auth.getName(), body.get("title"), body.get("detail"), body.get("projectId")));
    }

    @PostMapping(ApiPaths.INBOX + "/todos/{id}/requirement")
    public ApiResponse<InboxTodoDto> toRequirement(@PathVariable String id, @RequestBody Map<String, String> body,
                                                   Authentication auth) {
        return ApiResponse.ok(inbox.toRequirement(auth.getName(), id, body.get("projectId"), auth.getName()));
    }

    @PutMapping(ApiPaths.INBOX + "/todos/{id}")
    public ApiResponse<InboxTodoDto> setStatus(@PathVariable String id, @RequestBody Map<String, String> body,
                                               Authentication auth) {
        return ApiResponse.ok(inbox.setTodoStatus(auth.getName(), id, body.get("status")));
    }

    @PostMapping(ApiPaths.INBOX + "/todos/{id}/task")
    public ApiResponse<InboxTodoDto> toTask(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(inbox.toTask(auth.getName(), id, null));
    }
}
