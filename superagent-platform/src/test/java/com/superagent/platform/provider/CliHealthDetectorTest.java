package com.superagent.platform.provider;

import com.superagent.api.provider.ProviderDto;
import com.superagent.core.notify.NotificationDetector;
import com.superagent.core.notify.NotificationMessage;
import com.superagent.core.notify.NotificationPublisher;
import com.superagent.core.notify.NotificationSeverity;
import com.superagent.core.notify.NotificationStore;
import com.superagent.core.tenant.CompanyStore;
import com.superagent.core.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A configured CLI missing from its execution machine is warning; installed or unconfigured CLIs are quiet. */
class CliHealthDetectorTest {

    private final ProviderService providers = mock(ProviderService.class);
    private final NotificationStore store = mock(NotificationStore.class);
    private final NotificationPublisher publisher = mock(NotificationPublisher.class);
    private final CompanyStore companies = mock(CompanyStore.class);
    private final CliHealthDetector detector = new CliHealthDetector(providers, store, publisher, companies);

    @BeforeEach
    void defaults() {
        when(store.detector(anyString())).thenReturn(Optional.empty());
        when(providers.list()).thenReturn(List.of());
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void aConfiguredCliThatIsNotInstalledRaisesAWarning() {
        when(providers.list()).thenReturn(List.of(provider("claude", "Claude Code", "claude", false)));
        when(providers.canAuthenticate("claude")).thenReturn(true);

        TenantContext.run("acme", detector::evaluate);

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().source()).isEqualTo("capacity");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.MINOR);
        assertThat(sent.getValue().fingerprint()).isEqualTo("capacity:cli:claude");
        assertThat(sent.getValue().title()).contains("Claude Code");
        assertThat(sent.getValue().body()).contains("claude");
    }

    @Test
    void anInstalledConfiguredCliResolvesTheAlert() {
        when(providers.list()).thenReturn(List.of(provider("claude", "Claude Code", "claude", true)));
        when(providers.canAuthenticate("claude")).thenReturn(true);

        TenantContext.run("acme", detector::evaluate);

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("capacity:cli:claude", "CLI「Claude Code」已可用。");
    }

    @Test
    void anUnconfiguredCliThatIsNotInstalledIsIgnored() {
        when(providers.list()).thenReturn(List.of(provider("gemini", "Gemini CLI", "gemini", false)));
        when(providers.canAuthenticate("gemini")).thenReturn(false);

        TenantContext.run("acme", detector::evaluate);

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("capacity:cli:gemini", "CLI「Gemini CLI」已可用。");
    }

    @Test
    void aDisabledDetectorDoesNotListProvidersOrPublish() {
        when(store.detector("cli_health")).thenReturn(Optional.of(
                new NotificationDetector("cli_health", false, "{}", 60, null, null)));

        TenantContext.run("acme", detector::evaluate);

        verify(providers, never()).list();
        verify(publisher, never()).publish(any());
        verify(publisher, never()).resolve(anyString(), anyString());
    }

    private static ProviderDto provider(String key, String name, String cli, boolean installed) {
        return new ProviderDto("id-" + key, key, name, cli, true, true, true, false, installed, false,
                installed ? "1.0.0" : null, installed ? "ok" : "not_installed", List.of(), null, null, null,
                Instant.now(), Instant.now(), null, 0, false);
    }
}
