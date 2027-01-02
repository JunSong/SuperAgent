package com.superagent.core.asset;

import java.util.Map;

/** Ledger rows counted by kind and by layer; {@code orphan} counts those whose owner is gone. */
public record AssetTotals(long total, long orphan, Map<AssetKind, Long> byKind, Map<AssetLayer, Long> byLayer) {
}
