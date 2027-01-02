package com.superagent.core.asset;

/**
 * Filters pushed down to the ledger store. {@code titleContains} is matched literally, whatever case.
 * {@code hideRetired} is the default list, which leaves retired rows out. {@code scope} limits the rows to what one
 * person may see; null means every row of the company.
 */
public record AssetQuery(
        AssetKind kind,
        AssetLayer layer,
        String projectId,
        String ownerUserId,
        AssetStatus status,
        String titleContains,
        boolean hideRetired,
        AssetScope scope) {

    public static AssetQuery of(AssetKind kind, AssetLayer layer, String projectId, String ownerUserId,
                                AssetStatus status, String titleContains, boolean hideRetired) {
        return new AssetQuery(kind, layer, blankToNull(projectId), blankToNull(ownerUserId), status,
                blankToNull(titleContains), hideRetired, null);
    }

    public AssetQuery ofKind(AssetKind only) {
        return new AssetQuery(only, layer, projectId, ownerUserId, status, titleContains, hideRetired, scope);
    }

    public AssetQuery within(AssetScope only) {
        return new AssetQuery(kind, layer, projectId, ownerUserId, status, titleContains, hideRetired, only);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
