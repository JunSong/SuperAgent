package com.superagent.api.worker;

/**
 * Where someone runs an agent: {@code cloud} or {@code my_computer} (their own computer). {@code allowed}: whether
 * their company lets employees connect their own computers (when not, it is always the cloud).
 */
public record RunLocationDto(String runOn, boolean allowed) {
}
