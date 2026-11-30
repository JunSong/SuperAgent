package com.superagent.web.environment;

import com.superagent.api.environment.EnvironmentSoftwareDto;
import com.superagent.api.environment.SoftwareCatalogDto;
import com.superagent.api.ApiResponse;
import com.superagent.platform.environment.EnvironmentSoftwareService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.PathVariable;

@RestController
public class EnvironmentSoftwareController {
    private final EnvironmentSoftwareService service;

    public EnvironmentSoftwareController(EnvironmentSoftwareService service) { this.service = service; }

    @GetMapping("/api/v1/admin/environment/software")
    public ApiResponse<EnvironmentSoftwareDto> software() { return ApiResponse.ok(service.inspect()); }

    @GetMapping("/api/v1/admin/environment/software/catalog")
    public ApiResponse<SoftwareCatalogDto> catalog() { return ApiResponse.ok(service.catalog()); }

    @GetMapping("/api/v1/admin/environment/software/{id}")
    public ApiResponse<EnvironmentSoftwareDto> software(@PathVariable String id) { return ApiResponse.ok(service.inspectOne(id)); }
}
