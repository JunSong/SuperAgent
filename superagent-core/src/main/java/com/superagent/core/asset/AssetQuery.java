package com.superagent.core.asset;

/** Filters pushed down to the ledger store. {@code hideRetired} is the default list, which leaves retired rows out. */
public record AssetQuery(
        AssetKind kind,
        AssetLayer layer,
        String projectId,
        String ownerUserId,
        AssetStatus status,
        String titleContains,
        boolean hideRetired) {

    public static AssetQuery of(AssetKind kind, AssetLayer layer, String projectId, String ownerUserId,
                                AssetStatus status, String titleContains, boolean hideRetired) {
        return new AssetQuery(kind, layer, blankToNull(projectId), blankToNull(ownerUserId), status,
                blankToNull(titleContains), hideRetired);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
