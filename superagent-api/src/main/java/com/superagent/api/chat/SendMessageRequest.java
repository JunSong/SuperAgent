package com.superagent.api.chat;

import java.util.List;

/**
 * One user message to send; the reply streams back as Server-Sent Events. {@code images} (inline) and
 * {@code fileIds} (uploaded first, see the files API) are optional; with either, {@code content} may be blank.
 * {@code model}: the model the sender picked for this reply (null: the conversation's default).
 * {@code questionId}: to a task, the question this answers (see TaskCardDto); refused if it no longer asks that.
 */
public record SendMessageRequest(String content, List<ImageUploadDto> images, List<String> fileIds, String model,
                                 String questionId) {

    public SendMessageRequest {
        images = images == null ? List.of() : List.copyOf(images);
        fileIds = fileIds == null ? List.of() : List.copyOf(fileIds);
        model = model == null || model.isBlank() ? null : model.strip();
        questionId = questionId == null || questionId.isBlank() ? null : questionId;
    }

    public SendMessageRequest(String content, List<ImageUploadDto> images, List<String> fileIds) {
        this(content, images, fileIds, null, null);
    }

    public SendMessageRequest(String content) {
        this(content, List.of(), List.of());
    }
}
