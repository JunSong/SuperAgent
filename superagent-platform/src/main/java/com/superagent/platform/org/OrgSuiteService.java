package com.superagent.platform.org;

import com.superagent.api.org.OrgSuiteDto;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.platform.integration.IntegrationService;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;

/**
 * Which office suite the company's organisation follows and whether sync is on. It is the same integration the
 * Connections page configures: with sync on the organisation is read-only ({@code org.sync.mode=auto}); with sync
 * off (or no source) it is kept by hand ({@code manual}). Only one source is configured at a time.
 */
@Service
public class OrgSuiteService {

    public static final String PROVIDER = "org.sync.provider";
    public static final String AUTO_SYNC = "org.sync.auto";
    public static final String SYNC_STATUS = "org.sync.status";
    public static final String SYNC_ERROR = "org.sync.error";
    public static final String SYNC_DISABLED = "org.sync.disabled";
    /** Consecutive failed automatic syncs and when the next attempt is due; both are cleared by a good one. */
    public static final String SYNC_FAILURES = "org.sync.failures";
    public static final String SYNC_RETRY_AT = "org.sync.retryAt";
    /** The suites whose address book can feed the organisation; other office suites (Slack) have no directory. */
    public static final Set<String> SUITES = Set.copyOf(IntegrationService.directorySuiteKeys());

    private final SystemSettingStore settings;
    private final IntegrationService integrations;

    public OrgSuiteService(SystemSettingStore settings, IntegrationService integrations) {
        this.settings = settings;
        this.integrations = integrations;
    }

    public OrgSuiteDto get() {
        Map<String, String> all = settings.all();
        String provider = provider(all);
        return new OrgSuiteDto(provider, provider != null && "true".equals(all.get(AUTO_SYNC)));
    }

    /** The chosen suite, or null. */
    public String provider() {
        return provider(settings.all());
    }

    public OrgSuiteDto save(OrgSuiteDto.Save request) {
        String raw = request.provider() == null ? "" : request.provider().strip().toLowerCase();
        if (raw.isEmpty() || "none".equals(raw)) {
            settings.put(PROVIDER, "");
            settings.put(AUTO_SYNC, "false");
            settings.put(OrgService.SYNC_MODE, "manual");
            return get();
        }
        if (!SUITES.contains(raw)) {
            throw new IllegalArgumentException("Office suite must be one of " + SUITES);
        }
        integrations.enable(raw);
        boolean auto = request.autoSync() != null ? request.autoSync() : "true".equals(settings.all().get(AUTO_SYNC));
        settings.put(PROVIDER, raw);
        settings.put(AUTO_SYNC, auto ? "true" : "false");
        settings.put(OrgService.SYNC_MODE, auto ? "auto" : "manual");
        return get();
    }

    private static String provider(Map<String, String> all) {
        String p = all.get(PROVIDER);
        return p == null || p.isBlank() ? null : p;
    }
}
