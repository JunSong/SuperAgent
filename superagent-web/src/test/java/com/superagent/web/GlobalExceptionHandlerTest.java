package com.superagent.web;

import com.superagent.core.error.ForbiddenException;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A refusal reaches the client as itself, also from a stream endpoint whose caller accepts only text/event-stream. */
class GlobalExceptionHandlerTest {

    @RestController
    static class Streams {
        @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter stream() {
            throw new ForbiddenException("本公司还没有可用的大模型");
        }

        @org.springframework.web.bind.annotation.GetMapping("/download")
        void download() throws java.io.IOException {
            throw new org.apache.catalina.connector.ClientAbortException(new java.io.IOException("Broken pipe"));
        }
    }

    @Test
    void aRefusedStreamRequestGetsItsReasonNotA500() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new Streams()).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/stream").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.message").value("本公司还没有可用的大模型"));
    }

    @Test
    void aClientThatClosedTheConnectionIsNotAnError() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new Streams()).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/download"))
                .andExpect(status().isOk())
                .andExpect(content().string(""));
    }
}
