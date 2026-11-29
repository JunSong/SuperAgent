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

    public ChatModelController(ModelPriceService prices) {
        this.prices = prices;
    }

    @GetMapping(ApiPaths.CHAT_MODELS)
    public ApiResponse<ChatModelsDto> list() {
        return ApiResponse.ok(prices.chatChoices());
    }
}
