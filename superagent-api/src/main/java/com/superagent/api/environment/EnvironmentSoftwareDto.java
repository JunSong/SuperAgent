package com.superagent.api.environment;

import java.util.List;

public record EnvironmentSoftwareDto(String environment, boolean supported, List<SoftwareStatusDto> software) {
}
