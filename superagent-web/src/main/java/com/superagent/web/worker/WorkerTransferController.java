package com.superagent.web.worker;

import com.superagent.api.ApiPaths;
import com.superagent.worker.hub.HttpTransfers;
import com.superagent.worker.hub.WorkerService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;

/**
 * Where a Worker fetches (GET) or sends (PUT) a large file: a one-time slot the control plane made for that Worker,
 * claimed with the Worker's own credential. Anything else (no token, another Worker's slot, used or expired) gets a 404.
 */
@RestController
public class WorkerTransferController {

    private final WorkerService workers;
    private final HttpTransfers transfers;

    public WorkerTransferController(WorkerService workers, HttpTransfers transfers) {
        this.workers = workers;
        this.transfers = transfers;
    }

    @GetMapping(ApiPaths.WORKER_TRANSFER + "/{token}")
    public void fetch(@PathVariable String token, @RequestHeader(value = "Authorization", required = false) String auth,
                      HttpServletResponse response) throws IOException {
        Optional<HttpTransfers.Slot> slot = slot(token, auth).filter(s -> s.source() != null);
        if (slot.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        response.setContentType("application/octet-stream");
        try (InputStream in = slot.get().source()) {
            in.transferTo(response.getOutputStream());
        }
    }

    @PutMapping(ApiPaths.WORKER_TRANSFER + "/{token}")
    public void send(@PathVariable String token, @RequestHeader(value = "Authorization", required = false) String auth,
                     HttpServletRequest request, HttpServletResponse response) throws IOException {
        Optional<HttpTransfers.Slot> slot = slot(token, auth).filter(s -> s.sink() != null);
        if (slot.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        transfers.receive(slot.get(), request.getInputStream());
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    private Optional<HttpTransfers.Slot> slot(String token, String auth) {
        Optional<WorkerService.Caller> caller = auth != null && auth.startsWith("Bearer ")
                ? workers.authenticate(auth.substring(7).strip()) : Optional.empty();
        return caller.filter(c -> !c.registering()).flatMap(c -> transfers.take(token, c.known().id()));
    }
}
