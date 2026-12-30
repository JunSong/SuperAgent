package com.superagent.files;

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

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A failed active file-storage probe is one critical alert; a working store resolves it. */
class FileStorageHealthDetectorTest {

    private final FileStorageService storage = mock(FileStorageService.class);
    private final NotificationStore store = mock(NotificationStore.class);
    private final NotificationPublisher publisher = mock(NotificationPublisher.class);
    private final CompanyStore companies = mock(CompanyStore.class);
    private final FileStorageHealthDetector detector =
            new FileStorageHealthDetector(storage, store, publisher, companies);

    @BeforeEach
    void defaults() {
        when(store.detector(anyString())).thenReturn(Optional.empty());
        when(storage.activeType()).thenReturn("s3");
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    void aFailedProbeRaisesACriticalAlert() {
        doThrow(new IllegalArgumentException("存储连接测试失败：Access Denied")).when(storage).verifyActive();

        TenantContext.run("acme", detector::evaluate);

        ArgumentCaptor<NotificationMessage> sent = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(publisher).publish(sent.capture());
        assertThat(sent.getValue().source()).isEqualTo("capacity");
        assertThat(sent.getValue().severity()).isEqualTo(NotificationSeverity.CRITICAL);
        assertThat(sent.getValue().fingerprint()).isEqualTo("capacity:storage");
        assertThat(sent.getValue().title()).contains("s3");
        assertThat(sent.getValue().body()).contains("Access Denied");
    }

    @Test
    void aWorkingStoreResolvesTheStorageAlert() {
        TenantContext.run("acme", detector::evaluate);

        verify(publisher, never()).publish(any());
        verify(publisher).resolve("capacity:storage", "文件存储已恢复正常（s3）。");
    }

    @Test
    void aDisabledDetectorDoesNotProbeOrPublish() {
        when(store.detector("storage_health")).thenReturn(Optional.of(
                new NotificationDetector("storage_health", false, "{}", 300, null, null)));

        TenantContext.run("acme", detector::evaluate);

        verify(storage, never()).verifyActive();
        verify(storage, never()).activeType();
        verify(publisher, never()).publish(any());
        verify(publisher, never()).resolve(anyString(), anyString());
    }
}
