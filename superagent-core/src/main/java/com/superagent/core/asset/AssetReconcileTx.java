package com.superagent.core.asset;

import java.util.function.Supplier;

/**
 * One company's reconcile writes: a lock that other routers wait on, then the ledger rows and the success state
 * together. A failure rolls the writes back; the caller records the failure after that.
 */
public interface AssetReconcileTx {

    <T> T write(Supplier<T> work);
}
