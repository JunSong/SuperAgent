package com.superagent.worker.hub;

import com.superagent.core.settings.SystemSettingStore;
import org.springframework.stereotype.Service;

/**
 * The company's rules for its employees' own computers as personal Workers (v0.4 §7, §10), in its settings: whether
 * they may connect one at all (off by default).
 */
@Service
public class PersonalWorkerSettings implements com.superagent.core.usage.OwnAccountBilling {

    static final String ALLOWED = "worker.personal.allowed";

    private final SystemSettingStore settings;

    public PersonalWorkerSettings(SystemSettingStore settings) {
        this.settings = settings;
    }

    /** Whether the current company lets its employees connect their own computers. */
    public boolean allowed() {
        return "true".equals(settings.all().get(ALLOWED));
    }

    public void setAllowed(boolean allowed) {
        settings.put(ALLOWED, String.valueOf(allowed));
    }

    static final String COMPANY_PAYS = "worker.personal.company-pays";

    /** Unset: yes. An office computer works for the company, and the account on it is usually the company's. */
    @Override
    public boolean companyPays() {
        return !"false".equals(settings.all().get(COMPANY_PAYS));
    }

    public void setCompanyPays(boolean pays) {
        settings.put(COMPANY_PAYS, String.valueOf(pays));
    }

    static final String DEFAULT_RUN_ON = "worker.personal.default-run-on";

    /**
     * Where an employee's runs go until they choose for an agent: the cloud, or their own computer (a company whose
     * people work on their own computers and accounts); the cloud while employees can't connect theirs.
     */
    public String defaultRunOn() {
        return allowed() && com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER.equals(settings.all().get(DEFAULT_RUN_ON))
                ? com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER : com.superagent.core.worker.WorkerPreferenceStore.CLOUD;
    }

    public void setDefaultRunOn(String runOn) {
        if (!com.superagent.core.worker.WorkerPreferenceStore.MY_COMPUTER.equals(runOn)
                && !com.superagent.core.worker.WorkerPreferenceStore.CLOUD.equals(runOn)) {
            throw new IllegalArgumentException("默认运行位置只能是 cloud 或 my_computer");
        }
        settings.put(DEFAULT_RUN_ON, runOn);
    }

    static final String OFFLINE_WAIT = "worker.personal.offline-wait-minutes";
    /** The company's default: two hours. */
    static final int DEFAULT_OFFLINE_WAIT = 120;

    /**
     * How long a task set to run on an employee's computer waits for it to come online before it runs in the cloud,
     * in minutes; 0: it waits for good. The company's default.
     */
    public int offlineWaitMinutes() {
        return minutes(settings.all().get(OFFLINE_WAIT)).orElse(DEFAULT_OFFLINE_WAIT);
    }

    public void setOfflineWaitMinutes(int minutes) {
        settings.put(OFFLINE_WAIT, String.valueOf(checked(minutes)));
    }

    /** {@code user}'s own wait, if they set one. */
    public java.util.OptionalInt ownOfflineWait(String user) {
        return minutes(settings.all().get(OFFLINE_WAIT + ".user." + user)).map(java.util.OptionalInt::of)
                .orElse(java.util.OptionalInt.empty());
    }

    /** {@code minutes} null: back to the company's default. */
    public void setOwnOfflineWait(String user, Integer minutes) {
        settings.put(OFFLINE_WAIT + ".user." + user, minutes == null ? "" : String.valueOf(checked(minutes)));
    }

    /** How long {@code user}'s tasks wait for their computer; {@link java.time.Duration#ZERO}: for good. */
    public java.time.Duration offlineWait(String user) {
        java.util.OptionalInt own = ownOfflineWait(user);
        return java.time.Duration.ofMinutes(own.isPresent() ? own.getAsInt() : offlineWaitMinutes());
    }

    private static int checked(int minutes) {
        if (minutes < 0 || minutes > 7 * 24 * 60) {
            throw new IllegalArgumentException("等待时间要在 0 到 10080 分钟（7 天）之间，0 表示一直等");
        }
        return minutes;
    }

    private static java.util.Optional<Integer> minutes(String value) {
        if (value == null || value.isBlank()) {
            return java.util.Optional.empty();
        }
        try {
            return java.util.Optional.of(Integer.parseInt(value.strip()));
        } catch (NumberFormatException e) {
            return java.util.Optional.empty();
        }
    }
}
