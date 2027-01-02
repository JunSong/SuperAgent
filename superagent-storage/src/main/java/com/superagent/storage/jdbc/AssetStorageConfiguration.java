package com.superagent.storage.jdbc;

import com.superagent.core.asset.AssetReconcileTx;
import com.superagent.core.asset.AssetStore;
import com.superagent.core.asset.AssetSyncStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the asset ledger stores onto PostgreSQL. */
@Configuration(proxyBeanMethods = false)
public class AssetStorageConfiguration {

    @Bean
    AssetStore pgAssetStore(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgAssetStore(jdbc);
    }

    @Bean
    AssetSyncStore pgAssetSyncStore(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgAssetSyncStore(jdbc);
    }

    @Bean
    AssetReconcileTx pgAssetReconcileTx(@Qualifier("pgJdbcTemplate") JdbcTemplate jdbc) {
        return new PgAssetReconcileTx(jdbc);
    }
}
