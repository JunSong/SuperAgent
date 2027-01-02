package com.superagent.storage.jdbc;

import com.superagent.core.asset.AssetReconcileTx;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/** Company-scoped reconcile lock and transaction on the same tenant data source as the ledger stores. */
public class PgAssetReconcileTx implements AssetReconcileTx {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public PgAssetReconcileTx(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    @Override
    public <T> T write(Supplier<T> work) {
        return tx.execute(status -> {
            jdbc.query("SELECT pg_advisory_xact_lock(hashtext('superagent-assets'), hashtext(?))", rs -> {
            }, TenantSchema.company());
            return work.get();
        });
    }
}
