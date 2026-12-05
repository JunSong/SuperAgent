package com.superagent.core.apikey;

import java.util.List;
import java.util.Optional;

/** Persistence SPI for the company's API key pool (shared by every CLI). */
public interface ApiKeyStore {

    /** The company's keys, by priority (lowest first). */
    List<ApiKey> list();

    Optional<ApiKey> find(String id);

    ApiKey save(ApiKey key);

    void delete(String id);
}
