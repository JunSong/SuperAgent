package com.superagent.core.asset;

/** Lifecycle of a ledger row. {@code DELETED} is a file still in the trash; {@code RETIRED} means the source is gone. */
public enum AssetStatus {
    ACTIVE,
    ARCHIVED,
    DELETED,
    RETIRED,
    ORPHAN
}
