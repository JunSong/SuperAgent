package com.superagent.api.worker;

/** An employee's own wait for their computer, in minutes (0: for good; null: the company's). */
public record OfflineWaitDto(Integer minutes) {
}
