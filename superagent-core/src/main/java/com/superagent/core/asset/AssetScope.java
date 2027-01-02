package com.superagent.core.asset;

import java.util.Set;

/**
 * The rows one person may see: files by source id (they can be many, and are worked out from the files themselves),
 * every other kind by ledger id.
 */
public record AssetScope(Set<String> fileIds, Set<String> otherItemIds) {

    public AssetScope {
        fileIds = Set.copyOf(fileIds);
        otherItemIds = Set.copyOf(otherItemIds);
    }
}
