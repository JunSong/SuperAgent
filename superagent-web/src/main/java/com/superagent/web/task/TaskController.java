package com.superagent.web.task;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.chat.SendMessageRequest;
import com.superagent.api.task.CreateTaskRequest;
import com.superagent.api.task.TaskAgentOptionDto;
import com.superagent.api.task.TaskDetailDto;
import com.superagent.api.task.TaskDto;
import com.superagent.api.task.TaskEventDto;
import com.superagent.api.task.TaskPageDto;
import com.superagent.api.task.TaskStatsDto;
import com.superagent.api.task.TaskStateDto;
import com.superagent.core.chat.AgentType;
import com.superagent.core.provider.ProviderCatalog;
import com.superagent.platform.provider.ProviderService;
import com.superagent.runtime.attachment.ImageAttachmentStore;
import com.superagent.task.TaskService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;

/**
 * Task endpoints: create (which starts background execution), list/detail,
 * incremental event polling, steering (answer a confirmation / follow up), stop,
 * and soft delete. All use the standard {@link ApiResponse} envelope.
 */
@RestController
public class TaskController {

    private final TaskService taskService;
    private final ProviderService providerService;
    private final ImageAttachmentStore images;

    public TaskController(TaskService taskService, ProviderService providerService, ImageAttachmentStore images) {
        this.taskService = taskService;
        this.providerService = providerService;
        this.images = images;
    }

    @PostMapping(ApiPaths.TASKS)
    public ApiResponse<TaskDto> create(@RequestBody CreateTaskRequest request, Authentication auth) {
        return ApiResponse.ok(taskService.create(request, auth == null ? null : auth.getName()));
    }

    /** Agent CLIs a task can be created with (those with a runner here), and each one's models. */
    @GetMapping(ApiPaths.TASKS + "/agents")
    public ApiResponse<List<TaskAgentOptionDto>> agents() {
        return ApiResponse.ok(taskService.runnableAgents().stream()
                .sorted(Comparator.comparingInt(AgentType::ordinal))
                .map(a -> new TaskAgentOptionDto(a.cliName(),
                        ProviderCatalog.find(a.cliName()).map(ProviderCatalog.Entry::name).orElse(a.cliName()),
                        providerService.storedModels(a.cliName())))
                .toList());
    }

    /**
     * The signed-in user's own tasks; {@code status}: all | active | a task status; {@code tag}, {@code agent} and
     * {@code source} narrow it further. Subtasks are listed under their complex task, and automation tasks under their
     * automation, not here.
     */
    @GetMapping(ApiPaths.TASKS)
    public ApiResponse<TaskPageDto> list(@RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "20") int size,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) String tag,
                                         @RequestParam(required = false) String agent,
                                         @RequestParam(required = false) String source,
                                         @RequestParam(required = false) String project,
                                         Authentication auth) {
        // An automation's tasks show in its runs; the Work list leaves them out unless asked for (a project lists all of its own).
        String from = (source == null || source.isBlank()) && (project == null || project.isBlank()) ? TaskService.NOT_AUTOMATION : source;
        return ApiResponse.ok(taskService.page(auth.getName(), status, tag, agent, from, project, page, size));
    }

    /** What the user's tasks can be filtered by (tags, agents, sources), each with its count and cost. */
    @GetMapping(ApiPaths.TASKS + "/facets")
    public ApiResponse<com.superagent.api.task.TaskFacetsDto> facets(Authentication auth) {
        return ApiResponse.ok(taskService.facets(auth.getName()));
    }

    /** The complex task it's part of, its subtasks, and the tasks it carries on from or that carry on from it. */
    @GetMapping(ApiPaths.TASKS + "/{id}/relations")
    public ApiResponse<com.superagent.api.task.TaskRelationsDto> relations(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(taskService.relations(id, auth.getName()));
    }

    @PutMapping(ApiPaths.TASKS + "/{id}/tags")
    public ApiResponse<TaskDto> tags(@PathVariable String id, @RequestBody java.util.Map<String, java.util.List<String>> body,
                                     Authentication auth) {
        return ApiResponse.ok(taskService.setTags(id, auth.getName(), body.get("tags")));
    }

    @GetMapping(ApiPaths.TASKS + "/stats")
    public ApiResponse<TaskStatsDto> stats(Authentication auth) {
        return ApiResponse.ok(taskService.stats(auth.getName()));
    }

    /** How these tasks stand (those the user can see), as every place that shows them reads it. */
    @GetMapping(ApiPaths.TASKS + "/cards")
    public ApiResponse<List<com.superagent.api.task.TaskCardDto>> cards(@RequestParam List<String> ids, Authentication auth) {
        return ApiResponse.ok(taskService.cards(ids, auth.getName()));
    }

    @GetMapping(ApiPaths.TASKS + "/{id}")
    public ResponseEntity<ApiResponse<TaskDetailDto>> detail(@PathVariable String id, Authentication auth,
                                                             @org.springframework.web.bind.annotation.RequestHeader(
                                                                     value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        TaskDetailDto detail = taskService.detail(id, auth.getName());
        // Unchanged since the page last asked: 304, so a refresh costs no body.
        String etag = "\"" + Integer.toHexString(java.util.Objects.hash(detail.task().id(), detail.task().updatedAt(),
                detail.eventsTotal(), detail.messages().size(), detail.phases().size(),
                detail.harness() == null ? 0 : detail.harness().steps().size())) + "\"";
        if (etag.equals(ifNoneMatch)) {
            return ResponseEntity.status(304).eTag(etag).build();
        }
        return ResponseEntity.ok().eTag(etag).body(ApiResponse.ok(detail));
    }

    /** The flow's live record for polling: phases and harness view only, not the event stream. */
    @GetMapping(ApiPaths.TASKS + "/{id}/state")
    public ApiResponse<TaskStateDto> state(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(taskService.state(id, auth.getName()));
    }

    /** A piece of a task's flow record fetched when the page opens it (a coding task's diff of one file: part=diff, arg=path). */
    @GetMapping(ApiPaths.TASKS + "/{id}/parts/{part}")
    public ApiResponse<String> part(@PathVariable String id, @PathVariable String part,
                                    @org.springframework.web.bind.annotation.RequestParam(required = false) String arg,
                                    Authentication auth) {
        return ApiResponse.ok(taskService.harnessPart(id, auth.getName(), part, arg));
    }

    /** Events after a mark (polling), or the page before one (loading earlier history). */
    @GetMapping(ApiPaths.TASKS + "/{id}/events")
    public ApiResponse<List<TaskEventDto>> events(@PathVariable String id,
                                                  @RequestParam(defaultValue = "0") String after,
                                                  @RequestParam(required = false) String afterAt,
                                                  @RequestParam(defaultValue = "0") long before,
                                                  @RequestParam(defaultValue = "200") int limit,
                                                  Authentication auth) {
        List<TaskEventDto> events = before > 0
                ? taskService.eventsBefore(id, auth.getName(), before, Math.min(limit, 500))
                : taskService.eventsFrom(id, auth.getName(), parseInstant(afterAt), parseSeq(after),
                Math.min(limit, 500));
        return ApiResponse.ok(events);
    }

    /** A number the page may send imprecisely (a long beyond JavaScript's range) counts as "past everything". */
    private static long parseSeq(String value) {
        try {
            return Long.parseLong(value == null ? "0" : value.strip());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private static java.time.Instant parseInstant(String value) {
        try {
            return value == null || value.isBlank() ? null : java.time.Instant.parse(value.strip());
        } catch (RuntimeException e) {
            return null;
        }
    }

    @GetMapping(ApiPaths.TASKS + "/{id}/model-choices")
    public ApiResponse<List<com.superagent.api.task.TaskModelChoiceDto>> modelChoices(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(taskService.modelChoices(id, auth.getName()));
    }

        /** Where the task's time went: waiting to run, each turn's stages, waiting for replies. */
    @GetMapping(ApiPaths.TASKS + "/{id}/timing")
    public ApiResponse<com.superagent.api.timing.TaskTimingDto> timing(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(taskService.timing(id, auth.getName()));
    }

    @GetMapping(ApiPaths.TASKS + "/{id}/status")
    public ApiResponse<TaskDto> status(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(taskService.status(id, auth.getName()));
    }

    @PostMapping(ApiPaths.TASKS + "/{id}/messages")
    public ApiResponse<Void> sendMessage(@PathVariable String id, @RequestBody SendMessageRequest request,
                                         Authentication auth) {
        taskService.sendMessage(id, auth.getName(), request.content(), request.images(), request.fileIds());
        return ApiResponse.empty();
    }

    @GetMapping(ApiPaths.TASKS + "/{id}/messages/{messageId}/images/{index}")
    public ResponseEntity<byte[]> image(@PathVariable String id, @PathVariable String messageId,
                                        @PathVariable int index, Authentication auth) {
        taskService.status(id, auth.getName()); // someone else's task (and its images) doesn't exist for you
        return images.read(id, messageId, index).toResponse();
    }

    @PostMapping(ApiPaths.TASKS + "/{id}/stop")
    public ApiResponse<TaskDto> stop(@PathVariable String id, Authentication auth) {
        taskService.stop(id, auth.getName());
        // A task waiting for confirmation is settled immediately. Return that new state instead of an empty body:
        // consumers otherwise cannot distinguish a successful stop from a no-op/failed request.
        return ApiResponse.ok(taskService.status(id, auth.getName()));
    }

    /** A failed or stopped task goes on from where it stopped, as the same task. */
    @PostMapping(ApiPaths.TASKS + "/{id}/resume")
    public ApiResponse<TaskDto> resume(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(taskService.resume(id, auth.getName()));
    }

    /** "Don't wait, run it": a task waiting for others starts on the scheduler's next pass. */
    @PostMapping(ApiPaths.TASKS + "/{id}/run-now")
    public ApiResponse<TaskDto> runNow(@PathVariable String id, Authentication auth) {
        return ApiResponse.ok(taskService.runNow(id, auth.getName()));
    }

    @DeleteMapping(ApiPaths.TASKS + "/{id}")
    public ApiResponse<Void> delete(@PathVariable String id, Authentication auth) {
        taskService.delete(id, auth.getName());
        return ApiResponse.empty();
    }
}
