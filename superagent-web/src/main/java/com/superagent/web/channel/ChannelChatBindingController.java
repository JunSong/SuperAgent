package com.superagent.web.channel;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.channel.SaveChatBindingRequest;
import com.superagent.core.channel.ChannelChatBinding;
import com.superagent.event.channel.ChannelChatBindingService;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Which project a chat feeds: project owners bind and unbind it from the project page. */
@RestController
public class ChannelChatBindingController {

    private final ChannelChatBindingService bindings;

    public ChannelChatBindingController(ChannelChatBindingService bindings) {
        this.bindings = bindings;
    }

    // --- from the project page: members see the bound chats, the owner binds and unbinds them ---

    private com.superagent.project.ProjectService projects;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setProjects(com.superagent.project.ProjectService projects) {
        this.projects = projects;
    }

    private void requireOwner(String projectId, String user) {
        if (projects == null || !projects.owns(projectId, user)) {
            throw new com.superagent.core.error.ForbiddenException("只有项目所有者可以绑定群会话");
        }
    }

    @GetMapping(ApiPaths.PROJECTS + "/{id}/channels")
    public ApiResponse<List<ChannelChatBinding>> projectBindings(@PathVariable String id, Authentication auth) {
        if (projects == null || !projects.visible(id, auth.getName())) {
            throw new com.superagent.core.error.NotFoundException("项目不存在：" + id);
        }
        return ApiResponse.ok(bindings.byProject(id));
    }

    @PutMapping(ApiPaths.PROJECTS + "/{id}/channels")
    public ApiResponse<ChannelChatBinding> bindProject(@PathVariable String id,
                                                       @RequestBody SaveChatBindingRequest request,
                                                       Authentication auth) {
        requireOwner(id, auth.getName());
        ChannelChatBinding binding = bindings.bind(request.channel(), request.chatId(), id, auth.getName());
        if (request.robotWebhook() != null && !request.robotWebhook().isBlank()) {
            binding = bindings.setRobotWebhook(request.channel(), request.chatId(), request.robotWebhook());
        }
        return ApiResponse.ok(binding);
    }

    @DeleteMapping(ApiPaths.PROJECTS + "/{id}/channels")
    public ApiResponse<Void> unbindProject(@PathVariable String id, @RequestParam String channel,
                                           @RequestParam String chatId, Authentication auth) {
        requireOwner(id, auth.getName());
        if (bindings.find(channel, chatId).filter(b -> id.equals(b.projectId())).isEmpty()) {
            throw new com.superagent.core.error.NotFoundException("这个群没有绑定到本项目");
        }
        bindings.unbind(channel, chatId);
        return ApiResponse.empty();
    }
}
