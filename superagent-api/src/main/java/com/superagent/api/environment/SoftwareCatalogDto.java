package com.superagent.api.environment;

import java.util.List;

/** Built-in inventory available before any probes have run. */
public record SoftwareCatalogDto(String environment, boolean supported, List<String> software) { }
