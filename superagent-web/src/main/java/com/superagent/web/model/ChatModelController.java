package com.superagent.web.model;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.provider.ChatModelsDto;
import com.superagent.cost.ModelPriceService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The models anyone chatting may pick for a reply (the composer's model picker). */
@RestController
public class ChatModelController {

    private final ModelPriceService prices;
    private final com.superagent.agent.chat.ChatService chats;

    public ChatModelController(ModelPriceService prices, com.superagent.agent.chat.ChatService chats) {
        this.prices = prices;
        this.chats = chats;
    }

    /** The company's models, then the CLIs on the caller's own computer (for chats that run there). */
    @GetMapping(ApiPaths.CHAT_MODELS)
    public ApiResponse<ChatModelsDto> list(org.springframework.security.core.Authentication auth) {
        return ApiResponse.ok(prices.chatChoices().with(chats.ownComputerModels(auth.getName())));
    }
}
