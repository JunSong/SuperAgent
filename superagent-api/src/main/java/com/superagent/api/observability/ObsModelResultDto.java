package com.superagent.api.observability;

/** One model's task outcomes in one kind of work, for the capability page's last-30-days view. */
public record ObsModelResultDto(String model, String flow, int tasks, int done, int failed, double successRate,
                                double costUsd, double perSuccessUsd) {
}
