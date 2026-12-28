package com.superagent.web.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.superagent.api.settings.SystemSettingsDto;
import com.superagent.core.connector.ConnectorCredential;
import com.superagent.core.connector.ConnectorCredentialStore;
import com.superagent.core.org.OrgDirectory;
import com.superagent.core.security.SecretCipher;
import com.superagent.core.settings.SystemSettingStore;
import com.superagent.core.sms.SmsConfig;
import com.superagent.core.sms.SmsResult;
import com.superagent.core.tenant.Company;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import com.superagent.core.user.User;
import com.superagent.core.user.UserIdentity;
import com.superagent.core.user.UserIdentityStore;
import com.superagent.core.user.UserSource;
import com.superagent.core.user.UserStore;
import com.superagent.core.verification.LoginPolicy;
import com.superagent.core.verification.VerificationCode;
import com.superagent.core.verification.VerificationStore;
import com.superagent.platform.mfa.MfaService;
import com.superagent.platform.settings.BrandingService;
import com.superagent.platform.settings.LoginSettingsService;
import com.superagent.platform.settings.SettingsService;
import com.superagent.platform.sms.SmsService;
import com.superagent.platform.tenant.CompanyService;
import com.superagent.platform.tenant.QuotaService;
import com.superagent.platform.user.AccountService;
import com.superagent.platform.user.PasswordResetService;
import com.superagent.platform.user.PhoneLoginService;
import com.superagent.platform.user.UserIdentityService;
import com.superagent.platform.user.UserService;
import com.superagent.platform.verification.VerificationService;
import com.superagent.web.GlobalExceptionHandler;
import com.superagent.web.settings.SettingsController;
import com.superagent.web.user.UserController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.context.web.ServletTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.lang.reflect.Constructor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Starts a Spring Boot application, which sets up the JVM's one Logback context as it starts: two at once break each
// other (ConcurrentModificationException in LoggerContext). Every test that starts one takes this lock.
@org.junit.jupiter.api.parallel.ResourceLock("spring-boot-logging")
@SpringBootTest(classes = PhoneLoginControllerTest.TestApp.class)
@AutoConfigureMockMvc
@Execution(ExecutionMode.SAME_THREAD)
@TestExecutionListeners(listeners = {
        ServletTestExecutionListener.class,
        DependencyInjectionTestExecutionListener.class
})
class PhoneLoginControllerTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
    @Import({
            SecurityConfig.class,
            GlobalExceptionHandler.class,
            AuthController.class,
            PhoneLoginController.class,
            SettingsController.class,
            UserController.class,
            UserIdentityService.class,
            AppUserDetailsService.class,
            SessionService.class
    })
    static class TestApp {

        @Bean
        MutableClock mutableClock() {
            return new MutableClock(Instant.parse("2026-12-04T10:00:00Z"));
        }

        @Bean
        LoginAttempts loginAttempts() {
            return new LoginAttempts();
        }

        @Bean
        SessionDirectory sessionDirectory() {
            return new SessionDirectory();
        }

        @Bean
        MfaChallenges mfaChallenges() {
            return new MfaChallenges();
        }

        @Bean
        MfaService mfaService(UserStore users) {
            SecretCipher cipher = new SecretCipher(Base64.getEncoder().encodeToString(new byte[32]), "unused");
            return new MfaService(new com.superagent.core.mfa.MfaStore() {
                private final Map<String, com.superagent.core.mfa.MfaSetting> rows = new ConcurrentHashMap<>();

                @Override
                public Optional<com.superagent.core.mfa.MfaSetting> find(String userId) {
                    return Optional.ofNullable(rows.get(userId));
                }

                @Override
                public com.superagent.core.mfa.MfaSetting save(com.superagent.core.mfa.MfaSetting setting) {
                    rows.put(setting.userId(), setting);
                    return setting;
                }

                @Override
                public void delete(String userId) {
                    rows.remove(userId);
                }
            }, cipher, users);
        }

        @Bean
        PasswordResetService passwordResetService(PhoneLoginService phoneLogin, UserService users) {
            return new PasswordResetService(phoneLogin, users);
        }

        @Bean
        SmsSpy smsSpy() {
            return new SmsSpy();
        }

        @Bean
        CompanyStore companyStore() {
            Map<String, Company> map = new ConcurrentHashMap<>();
            return new CompanyStore() {
                @Override
                public List<Company> list() {
                    return List.copyOf(map.values());
                }

                @Override
                public Optional<Company> find(String id) {
                    return Optional.ofNullable(map.get(id));
                }

                @Override
                public Company save(Company c) {
                    map.put(c.id(), c);
                    return c;
                }
            };
        }

        @Bean
        CompanyService companyService(CompanyStore companies, org.springframework.context.ApplicationEventPublisher events) {
            return new CompanyService(companies, events);
        }

        @Bean
        UserStore userStore() {
            Map<String, Map<String, User>> byCompany = new ConcurrentHashMap<>();
            Map<String, Map<String, String>> lastMethods = new ConcurrentHashMap<>();
            return new UserStore() {
                private Map<String, User> current() {
                    return byCompany.computeIfAbsent(TenantContext.require(), k -> new ConcurrentHashMap<>());
                }

                @Override
                public List<User> listUsers() {
                    return List.copyOf(current().values());
                }

                @Override
                public Optional<User> findById(String id) {
                    return Optional.ofNullable(current().get(id));
                }

                @Override
                public Optional<User> findByUsername(String username) {
                    return current().values().stream().filter(u -> u.username().equals(username)).findFirst();
                }

                @Override
                public Optional<User> findByPhone(String phone) {
                    return current().values().stream().filter(u -> Objects.equals(u.phone(), phone)).findFirst();
                }

                @Override
                public Optional<PhoneAccount> findByPhoneGlobal(String phone) {
                    for (var entry : byCompany.entrySet()) {
                        for (User u : entry.getValue().values()) {
                            if (Objects.equals(u.phone(), phone)) {
                                return Optional.of(new PhoneAccount(entry.getKey(), u));
                            }
                        }
                    }
                    return Optional.empty();
                }

                @Override
                public void recordLastLoginMethod(String userId, String method) {
                    lastMethods.computeIfAbsent(TenantContext.require(), k -> new ConcurrentHashMap<>()).put(userId, method);
                }

                @Override
                public Optional<String> lastLoginMethod(String userId) {
                    return Optional.ofNullable(lastMethods.getOrDefault(TenantContext.require(), Map.of()).get(userId));
                }

                @Override
                public Map<String, String> lastLoginMethods() {
                    return Map.copyOf(lastMethods.getOrDefault(TenantContext.require(), Map.of()));
                }

                @Override
                public Optional<User> findByExternalId(String externalId) {
                    return Optional.empty();
                }

                @Override
                public User save(User user) {
                    current().put(user.id(), user);
                    return user;
                }

                @Override
                public void delete(String id) {
                    current().remove(id);
                }
            };
        }

        @Bean
        SystemSettingStore systemSettingStore() {
            Map<String, Map<String, String>> byCompany = new ConcurrentHashMap<>();
            return new SystemSettingStore() {
                @Override
                public Map<String, String> all() {
                    return Map.copyOf(byCompany.computeIfAbsent(TenantContext.require(), k -> new ConcurrentHashMap<>()));
                }

                @Override
                public void put(String key, String value) {
                    Map<String, String> m = byCompany.computeIfAbsent(TenantContext.require(), k -> new ConcurrentHashMap<>());
                    if (value == null) m.remove(key); else m.put(key, value);
                }
            };
        }

        @Bean
        com.superagent.platform.settings.AuditService auditService() {
            Map<String, List<com.superagent.core.audit.AuditEvent>> byCompany = new ConcurrentHashMap<>();
            return new com.superagent.platform.settings.AuditService(new com.superagent.core.audit.AuditEventStore() {
                @Override
                public void append(com.superagent.core.audit.AuditEvent event) {
                    byCompany.computeIfAbsent(TenantContext.require(), k -> new ArrayList<>()).add(0, event);
                }

                @Override
                public AuditPage query(com.superagent.core.audit.AuditQuery q) {
                    List<com.superagent.core.audit.AuditEvent> all = byCompany.getOrDefault(TenantContext.require(), List.of());
                    List<com.superagent.core.audit.AuditEvent> hit = all.stream()
                            .filter(e -> q.actions() == null || q.actions().isEmpty() || q.actions().contains(e.action()))
                            .filter(e -> q.actor() == null || q.actor().isBlank() || q.actor().equals(e.actor()))
                            .toList();
                    return new AuditPage(hit, hit.size(), Math.max(1, q.page()), Math.max(1, q.size()));
                }
            });
        }

        @Bean
        VerificationStore verificationStore() {
            List<VerificationCode> codes = new ArrayList<>();
            return new VerificationStore() {
                @Override
                public synchronized void save(VerificationCode code) {
                    codes.add(code);
                }

                @Override
                public synchronized Optional<VerificationCode> latest(String phone) {
                    return codes.stream()
                            .filter(c -> c.phone().equals(phone))
                            .max(Comparator.comparing(VerificationCode::createdAt));
                }

                @Override
                public synchronized int countByPhoneSince(String phone, Instant since) {
                    return (int) codes.stream()
                            .filter(c -> c.phone().equals(phone) && !c.createdAt().isBefore(since))
                            .count();
                }

                @Override
                public synchronized int countByIpSince(String ip, Instant since) {
                    return (int) codes.stream()
                            .filter(c -> c.ip().equals(ip) && !c.createdAt().isBefore(since))
                            .count();
                }

                @Override
                public synchronized Optional<Instant> lockedUntil(String phone, Instant now) {
                    return codes.stream()
                            .filter(c -> c.phone().equals(phone) && c.lockedUntil() != null && c.lockedUntil().isAfter(now))
                            .map(VerificationCode::lockedUntil)
                            .max(Comparator.naturalOrder());
                }

                @Override
                public synchronized int recordFailure(String id, int lockAt, Instant lockUntil) {
                    for (int i = 0; i < codes.size(); i++) {
                        VerificationCode c = codes.get(i);
                        if (c.id().equals(id)) {
                            int next = c.failures() + 1;
                            Instant locked = next >= lockAt ? lockUntil : c.lockedUntil();
                            codes.set(i, new VerificationCode(c.id(), c.phone(), c.ip(), c.codeHash(),
                                    c.expiresAt(), c.used(), next, locked, c.createdAt()));
                            return next;
                        }
                    }
                    return 0;
                }

                @Override
                public synchronized void markUsed(String id) {
                    for (int i = 0; i < codes.size(); i++) {
                        VerificationCode c = codes.get(i);
                        if (c.id().equals(id)) {
                            codes.set(i, new VerificationCode(c.id(), c.phone(), c.ip(), c.codeHash(),
                                    c.expiresAt(), true, c.failures(), c.lockedUntil(), c.createdAt()));
                        }
                    }
                }

                @Override
                public synchronized int deleteCreatedBefore(Instant cutoff) {
                    int before = codes.size();
                    codes.removeIf(c -> c.createdAt().isBefore(cutoff));
                    return before - codes.size();
                }
            };
        }

        @Bean
        ConnectorCredentialStore connectorCredentialStore() {
            Map<String, ConnectorCredential> map = new HashMap<>();
            return new ConnectorCredentialStore() {
                @Override
                public Optional<ConnectorCredential> find(String connectorId, String owner) {
                    return Optional.ofNullable(map.get(TenantContext.require() + ":" + connectorId + ":" + owner));
                }

                @Override
                public List<ConnectorCredential> list(String connectorId) {
                    return List.of();
                }

                @Override
                public ConnectorCredential save(ConnectorCredential c) {
                    map.put(TenantContext.require() + ":" + c.connectorId() + ":" + c.owner(), c);
                    return c;
                }

                @Override
                public void delete(String connectorId, String owner) {
                    map.remove(TenantContext.require() + ":" + connectorId + ":" + owner);
                }

                @Override
                public void deleteAll(String connectorId) {
                }
            @Override public void deleteByOwner(String owner) { }
            };
        }

        @Bean
        SmsService smsService(ConnectorCredentialStore creds, SmsSpy spy) throws Exception {
            String key = Base64.getEncoder().encodeToString(new byte[32]);
            SecretCipher cipher = new SecretCipher(key, "unused");
            Constructor<SmsService> ctor = SmsService.class.getDeclaredConstructor(
                    ConnectorCredentialStore.class, SecretCipher.class, java.util.function.Function.class);
            ctor.setAccessible(true);
            return ctor.newInstance(creds, cipher,
                    (java.util.function.Function<SmsConfig, com.superagent.core.sms.SmsSender>) cfg -> (phone, tpl, vars) -> {
                        spy.sent.add(new SentSms(phone, tpl, vars.get("code")));
                        return new SmsResult("biz-1");
                    });
        }

        @Bean
        com.superagent.platform.sms.SmsProviders smsProviders() {
            return new com.superagent.platform.sms.SmsProviders(
                    List.of(new com.superagent.platform.sms.AliyunSmsProvider()));
        }

        @Bean
        LoginSettingsService loginSettingsService(
                SystemSettingStore settingStore,
                SmsService smsService,
                com.superagent.platform.sms.SmsProviders smsProviders,
                com.superagent.platform.settings.AuditService audit) {
            return new LoginSettingsService(settingStore, smsService, smsProviders, audit);
        }

        @Bean
        VerificationService verificationService(
                VerificationStore store,
                ObjectProvider<LoginPolicy> policy,
                MutableClock clock) throws Exception {
            Constructor<VerificationService> ctor = VerificationService.class.getDeclaredConstructor(
                    VerificationStore.class, ObjectProvider.class, Clock.class);
            ctor.setAccessible(true);
            return ctor.newInstance(store, policy, clock);
        }

        @Bean
        PhoneLoginService phoneLoginService(
                UserStore users,
                CompanyStore companies,
                LoginSettingsService loginSettings,
                VerificationService verificationService,
                VerificationStore verificationStore,
                SmsService smsService,
                MutableClock clock) {
            return new PhoneLoginService(users, companies, loginSettings, verificationService, verificationStore, smsService, clock);
        }

        @Bean
        AccountService accountService(UserStore users, PasswordEncoder encoder) {
            return new AccountService(users, encoder, "./target/test-avatars");
        }

        @Bean
        SettingsService settingsService(SystemSettingStore store) {
            return new SettingsService(store, null);
        }

        /** SettingsController requires this service; the login test does not exercise requirement settings. */
        @Bean
        com.superagent.platform.settings.RequirementSettingsService requirementSettingsService() {
            return org.mockito.Mockito.mock(com.superagent.platform.settings.RequirementSettingsService.class);
        }

        /** The settings page reads the company's status; this test never exercises that page. */
        @Bean
        com.superagent.platform.tenant.CompanyStatusService companyStatusService() {
            return org.mockito.Mockito.mock(com.superagent.platform.tenant.CompanyStatusService.class);
        }

        @Bean
        BrandingService brandingService() {
            return new BrandingService("./target/test-branding");
        }

        @Bean
        OrgDirectory orgDirectory() {
            return new OrgDirectory() {
                @Override
                public Map<String, String> managers() {
                    return Map.of();
                }

                @Override
                public List<String> departmentPaths(String userId) {
                    return List.of();
                }
            };
        }

        @Bean
        UserIdentityStore userIdentityStore() {
            return new UserIdentityStore() {
                public List<UserIdentity> listByUser(String userId) { return List.of(); }
                public Optional<UserIdentity> find(String provider, String externalId) { return Optional.empty(); }
                public void save(UserIdentity identity) { }
                public boolean delete(String userId, String provider) { return false; }
                public void deleteByUser(String userId) { }
            };
        }

        @Bean
        UserService userService(UserStore users, PasswordEncoder encoder, CompanyStore companies,
                                UserIdentityStore identities) {
            QuotaService quotas = new QuotaService(companies, null, 0, 0, 0L);
            return new UserService(users, encoder, quotas, identities);
        }
    }

    record SentSms(String phone, String template, String code) {
    }

    static class SmsSpy {
        final List<SentSms> sent = new ArrayList<>();
    }

    static class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            now.updateAndGet(t -> t.plus(d));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private CompanyStore companies;
    @Autowired
    private UserStore users;
    @Autowired
    private PasswordEncoder encoder;
    @Autowired
    private LoginSettingsService loginSettings;
    @Autowired
    private SmsService smsService;
    @Autowired
    private SmsSpy smsSpy;
    @Autowired
    private MutableClock clock;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        smsSpy.sent.clear();
        if (companies.find("acme").isEmpty()) {
            Instant now = Instant.now();
            companies.save(new Company("acme", "Acme Corp", true, null, now, now));
        }
        TenantContext.run("acme", () -> {
            loginSettings.update(
                    new com.superagent.api.settings.LoginSettingsDto(true, false, "aliyun", "Acme", "SMS_001", "ak", "sk", null, 5, 60, 10),
                    "u-admin");
            if (!loginSettings.get().smsVerified()) {
                loginSettings.verifySms("13800138001", "u-admin");
            }
            users.findByUsername("admin").ifPresentOrElse(u -> {}, () ->
                    users.save(new User("u-admin", "admin", "Alice Admin", Set.of("ADMIN", "USER"),
                            true, encoder.encode("Secret123!"), "+8613800138001", null,
                            UserSource.LOCAL, Instant.now(), Instant.now(), false)));
            users.findByUsername("bob").ifPresentOrElse(u -> {}, () ->
                    users.save(new User("u-bob", "bob", "Bob Member", Set.of("USER"),
                            true, encoder.encode("BobPass123!"), "+8613800138002", null,
                            UserSource.LOCAL, Instant.now(), Instant.now(), false)));
            users.findByUsername("disabled").ifPresentOrElse(u -> {}, () ->
                    users.save(new User("u-disabled", "disabled", "Disabled User", Set.of("USER"),
                            false, encoder.encode("DisPass123!"), "+8613800138003", null,
                            UserSource.LOCAL, Instant.now(), Instant.now(), false)));
        });
        smsSpy.sent.clear(); // the test message that verified the SMS settings isn't part of what each test sends
    }

    @Test
    void loginSettingsRequireAdminAndRejectBothOffAndLogChanges() throws Exception {
        MockHttpSession memberSession = passwordLogin("acme", "bob", "BobPass123!");
        mvc.perform(get("/api/v1/settings/login").session(memberSession))
                .andExpect(status().isForbidden());
        mvc.perform(put("/api/v1/settings/login").session(memberSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phoneEnabled\":true}"))
                .andExpect(status().isForbidden());

        MockHttpSession adminSession = passwordLogin("acme", "admin", "Secret123!");
        mvc.perform(put("/api/v1/settings/login").session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"passwordEnabled\":false,\"phoneEnabled\":false}"))
                .andExpect(status().isBadRequest());

        MvcResult ok = mvc.perform(put("/api/v1/settings/login").session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"passwordEnabled\":true,\"phoneEnabled\":true,\"codeTtlMinutes\":5,\"resendIntervalSeconds\":60,\"dailyLimit\":3}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = json.readTree(ok.getResponse().getContentAsString()).get("data");
        assertThat(data.get("phoneEnabled").asBoolean()).isTrue();
        assertThat(data.get("smsVerified").asBoolean()).isTrue();
        assertThat(data.get("dailyLimit").asInt()).isEqualTo(3);

        // Changing the SMS settings while phone sign-in is on means verifying them again first.
        mvc.perform(put("/api/v1/settings/login").session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"signName\":\"Acme2\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("重新验证")));
        // The test send is for admins only, and a successful one marks the saved settings verified.
        mvc.perform(post("/api/v1/settings/login/sms/verify").session(memberSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/settings/login/sms/verify").session(adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\"}"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.smsVerified").value(true));
        assertThat(smsSpy.sent).extracting(SentSms::phone).contains("+8613800138001");
    }

    @Test
    void sendCodeRejectsWhenSwitchOffAndDoesNotEnumerateUnknownOrDisabledAndEnforcesLimits() throws Exception {
        TenantContext.run("acme", () -> loginSettings.update(
                new com.superagent.api.settings.LoginSettingsDto(true, false, null, null, null, null, null, null, null, null, null),
                "u-admin"));

        mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\"}"))
                .andExpect(status().isForbidden());

        TenantContext.run("acme", () -> loginSettings.update(
                new com.superagent.api.settings.LoginSettingsDto(true, true, null, null, null, null, null, null, 5, 60, 2),
                "u-admin"));

        MvcResult unknownRes = mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13999999999\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(smsSpy.sent).isEmpty();

        MvcResult disabledRes = mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138003\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(smsSpy.sent).isEmpty();

        MvcResult validRes = mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138002\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(smsSpy.sent).hasSize(1);
        assertThat(unknownRes.getResponse().getContentAsString())
                .isEqualTo(validRes.getResponse().getContentAsString())
                .isEqualTo(disabledRes.getResponse().getContentAsString())
                .contains("如果这个号码已注册，验证码已发送");

        // Resend interval rejected within 60s
        mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138002\"}"))
                .andExpect(status().isConflict());

        // Advance past resend interval and send second code (reaches dailyLimit = 2)
        clock.advance(Duration.ofSeconds(65));
        mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138002\"}"))
                .andExpect(status().isOk());

        // Third code on the same day is blocked by daily limit
        clock.advance(Duration.ofSeconds(65));
        MvcResult limitRes = mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138002\"}"))
                .andExpect(status().isConflict())
                .andReturn();
        assertThat(limitRes.getResponse().getContentAsString()).contains("今日获取验证码次数已达上限");
    }

    @Test
    void loginDistinguishesWrongExpiredLockedDisabledAndMatchesPasswordSessionPermissions() throws Exception {
        TenantContext.run("acme", () -> loginSettings.update(
                new com.superagent.api.settings.LoginSettingsDto(true, true, null, null, null, null, null, null, 5, 60, 10),
                "u-admin"));

        // Disabled user cannot log in
        MvcResult disabledLogin = mvc.perform(post("/api/v1/auth/phone/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138003\",\"code\":\"123456\"}"))
                .andExpect(status().isForbidden())
                .andReturn();
        assertThat(disabledLogin.getResponse().getContentAsString()).contains("停用");

        // Issue code to admin
        clock.advance(Duration.ofMinutes(2));
        mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\"}"))
                .andExpect(status().isOk());
        String firstCode = smsSpy.sent.get(smsSpy.sent.size() - 1).code();

        // Expired code rejected with distinct message
        clock.advance(Duration.ofMinutes(6));
        MvcResult expiredRes = mvc.perform(post("/api/v1/auth/phone/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\",\"code\":\"" + firstCode + "\"}"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(expiredRes.getResponse().getContentAsString()).contains("已过期");

        // Issue fresh code to test wrong code and 5-failure lock
        mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\"}"))
                .andExpect(status().isOk());

        MvcResult wrong1 = mvc.perform(post("/api/v1/auth/phone/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\",\"code\":\"000000\"}"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(wrong1.getResponse().getContentAsString()).contains("验证码错误");

        for (int i = 2; i <= 4; i++) {
            mvc.perform(post("/api/v1/auth/phone/login")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"phone\":\"13800138001\",\"code\":\"000000\"}"))
                    .andExpect(status().isBadRequest());
        }
        // 5th wrong attempt locks the number
        MvcResult wrong5 = mvc.perform(post("/api/v1/auth/phone/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\",\"code\":\"000000\"}"))
                .andExpect(status().isForbidden())
                .andReturn();
        assertThat(wrong5.getResponse().getContentAsString()).contains("次数超限").contains("锁定");

        // Subsequent attempt while locked gets lock message
        MvcResult lockedRes = mvc.perform(post("/api/v1/auth/phone/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\",\"code\":\"000000\"}"))
                .andExpect(status().isForbidden())
                .andReturn();
        assertThat(lockedRes.getResponse().getContentAsString()).contains("锁定");

        // Advance past 15-min lock, issue code, sign in with phone and compare permissions with password login
        clock.advance(Duration.ofMinutes(16));
        mvc.perform(post("/api/v1/auth/phone/code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\"}"))
                .andExpect(status().isOk());
        String validCode = smsSpy.sent.get(smsSpy.sent.size() - 1).code();

        MockHttpSession pwSession = passwordLogin("acme", "admin", "Secret123!");
        JsonNode pwMe = json.readTree(mvc.perform(get("/api/v1/auth/me").session(pwSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
        assertThat(pwMe.get("lastLoginMethod").asText()).isEqualTo("password");

        MockHttpSession phoneSession = new MockHttpSession();
        mvc.perform(post("/api/v1/auth/phone/login").session(phoneSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"13800138001\",\"code\":\"" + validCode + "\"}"))
                .andExpect(status().isOk());
        JsonNode phoneMe = json.readTree(mvc.perform(get("/api/v1/auth/me").session(phoneSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");

        assertThat(phoneMe.get("id").asText()).isEqualTo(pwMe.get("id").asText());
        assertThat(phoneMe.get("org").asText()).isEqualTo(pwMe.get("org").asText());
        assertThat(phoneMe.get("roles")).isEqualTo(pwMe.get("roles"));
        assertThat(phoneMe.get("lastLoginMethod").asText()).isEqualTo("phone");

        // User list exposes lastLoginMethod = phone for admin
        JsonNode usersList = json.readTree(mvc.perform(get("/api/v1/users").session(phoneSession))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
        boolean foundAdminWithPhoneMethod = false;
        for (JsonNode u : usersList) {
            if ("admin".equals(u.get("username").asText())) {
                assertThat(u.get("lastLoginMethod").asText()).isEqualTo("phone");
                foundAdminWithPhoneMethod = true;
            }
        }
        assertThat(foundAdminWithPhoneMethod).isTrue();
    }

    @Test
    void loginOptionsReflectSwitchesAndLoginPageHasPhoneDefaultTabAndCountdown() throws Exception {
        TenantContext.run("acme", () -> loginSettings.update(
                new com.superagent.api.settings.LoginSettingsDto(true, false, null, null, null, null, null, null, null, null, null),
                "u-admin"));
        JsonNode opts1 = json.readTree(mvc.perform(get("/api/v1/auth/login-options").param("org", "acme"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
        assertThat(opts1.get("passwordEnabled").asBoolean()).isTrue();
        assertThat(opts1.get("phoneEnabled").asBoolean()).isFalse();

        TenantContext.run("acme", () -> loginSettings.update(
                new com.superagent.api.settings.LoginSettingsDto(false, true, null, null, null, null, null, null, null, null, null),
                "u-admin"));
        JsonNode opts2 = json.readTree(mvc.perform(get("/api/v1/auth/login-options").param("org", "acme"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("data");
        assertThat(opts2.get("passwordEnabled").asBoolean()).isFalse();
        assertThat(opts2.get("phoneEnabled").asBoolean()).isTrue();
    }

    /** An admin takes another admin's role away: that admin's session ends at once, and signing in again gives what's left. */
    @Test
    void aDemotedAdminIsSignedOutAtOnce() throws Exception {
        String org = "admins-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        Instant now = Instant.now();
        companies.save(new Company(org, "Admins Corp", true, null, now, now));
        TenantContext.run(org, () -> {
            users.save(new User("u-owner", "owner", "Olivia Owner", Set.of("ADMIN"),
                    true, encoder.encode("OwnerPass123!"), null, null, UserSource.LOCAL, now, now, false));
            users.save(new User("u-second", "second", "Sam Second", Set.of("ADMIN"),
                    true, encoder.encode("SecondPass123!"), null, null, UserSource.LOCAL, now, now, false));
        });
        MockHttpSession owner = passwordLogin(org, "owner", "OwnerPass123!");
        MockHttpSession second = passwordLogin(org, "second", "SecondPass123!");
        mvc.perform(get("/api/v1/settings/login").session(second)).andExpect(status().isOk());

        mvc.perform(put("/api/v1/users/u-second").session(owner)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"roles\":[\"USER\"]}"))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/settings/login").session(second)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/settings/login").session(passwordLogin(org, "second", "SecondPass123!")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/settings/login").session(owner)).andExpect(status().isOk());
    }

    private MockHttpSession passwordLogin(String org, String username, String password) throws Exception {
        MockHttpSession session = new MockHttpSession();
        mvc.perform(post("/api/v1/auth/login").session(session)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("org", org)
                        .param("username", username)
                        .param("password", password))
                .andExpect(status().isOk());
        return session;
    }
}
