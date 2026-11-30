package com.superagent.api.environment;

import java.time.Instant;

/** A software check in one execution environment; unknown versions are represented by null. */
public record SoftwareStatusDto(String id, boolean installed, String version, String path, String latestVersion,
                                String latestSource, Boolean updateAvailable, String error, Instant checkedAt) {
}
