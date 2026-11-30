package com.superagent.platform.environment;

import com.superagent.api.provider.FfmpegDto;
import com.superagent.api.provider.NodeRuntimeDto;
import com.superagent.platform.provider.FfmpegService;
import com.superagent.platform.provider.NodeRuntimeService;
import com.superagent.platform.provider.ProviderProbe;
import com.superagent.runtime.cli.CliPaths;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EnvironmentSoftwareServiceTest {
    @Test
    void localStatusKeepsFailedLatestChecksUnknown() throws Exception {
        NodeRuntimeService node = mock(NodeRuntimeService.class);
        FfmpegService ffmpeg = mock(FfmpegService.class);
        CliPaths paths = mock(CliPaths.class);
        when(node.status()).thenReturn(new NodeRuntimeDto("20.1.0", "system", "/node", false, null, null, false));
        when(node.latestLts()).thenThrow(new IOException("offline"));
        when(ffmpeg.status()).thenReturn(new FfmpegDto(false, null, null, false, null, null, false));
        when(paths.find(anyString())).thenReturn(Optional.empty());
        var result = new EnvironmentSoftwareService(node, ffmpeg, paths, mock(ProviderProbe.class), "local").inspect();
        assertThat(result.supported()).isTrue();
        assertThat(result.software()).hasSize(4);
        assertThat(result.software().get(0).installed()).isTrue();
        assertThat(result.software().get(0).latestVersion()).isNull();
        assertThat(result.software().get(0).updateAvailable()).isNull();
        assertThat(result.software().get(3).installed()).isFalse();
        assertThat(result.software().get(3).error()).isNotBlank();
    }

    @Test
    void nonlocalRuntimeNeverReportsHostSoftware() {
        NodeRuntimeService node = mock(NodeRuntimeService.class);
        FfmpegService ffmpeg = mock(FfmpegService.class);
        var result = new EnvironmentSoftwareService(node, ffmpeg, mock(CliPaths.class), mock(ProviderProbe.class), "microvm").inspect();
        assertThat(result.supported()).isFalse();
        assertThat(result.environment()).isEqualTo("microvm");
        assertThat(result.software()).isEmpty();
        verifyNoInteractions(node, ffmpeg);
    }

    @Test
    void catalogIsImmediateAndIndividualProbesAreIsolated() {
        NodeRuntimeService node = mock(NodeRuntimeService.class);
        FfmpegService ffmpeg = mock(FfmpegService.class);
        CliPaths paths = mock(CliPaths.class);
        ProviderProbe probe = mock(ProviderProbe.class);
        when(paths.find(anyString())).thenReturn(Optional.empty());
        when(probe.latestNpmVersion("npm")).thenReturn(Optional.empty());
        var service = new EnvironmentSoftwareService(node, ffmpeg, paths, probe, "local");
        assertThat(service.catalog().software()).containsExactly("node", "npm", "git", "ffmpeg");
        verifyNoInteractions(node, ffmpeg, paths, probe);
        assertThat(service.inspectOne("npm").software()).singleElement().satisfies(item -> {
            assertThat(item.installed()).isFalse();
            assertThat(item.updateAvailable()).isNull();
        });
        verifyNoInteractions(node, ffmpeg);
    }

    @Test
    void comparisonDoesNotTreatUnknownAsUpToDate() {
        assertThat(EnvironmentSoftwareService.newer("7.1", "7.0.3")).isTrue();
        assertThat(EnvironmentSoftwareService.newer("7.1", "7.1.0")).isFalse();
        assertThat(EnvironmentSoftwareService.newer("unknown", "7.1.0")).isNull();
    }
}
