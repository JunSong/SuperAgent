package com.superagent.api.quota;

import java.time.LocalDate;

/**
 * One person's monthly quota in USD: {@code usedUsd} this month, {@code limitUsd} (null = no limit), {@code own} whether
 * it's set apart for them rather than the company default, {@code resetsOn} the day it starts again.
 */
public record QuotaDto(String user, double usedUsd, Double limitUsd, boolean own, LocalDate resetsOn, int percent,
                       boolean exhausted) {

    /** An admin setting someone's limit: {@code usd}, or {@code unlimited}; neither = back to the company default. */
    public record SetLimit(Double usd, Boolean unlimited) {
    }
}
