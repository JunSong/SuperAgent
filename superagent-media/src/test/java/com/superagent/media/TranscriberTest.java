package com.superagent.media;

import com.superagent.core.chat.RunCredential;
import com.superagent.core.error.NeedsUserException;
import com.superagent.core.usage.UsageContext;
import com.superagent.core.usage.UsageRecorder;
import com.superagent.platform.provider.CredentialService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Speech to text on the company's OpenAI keys: timings become SRT, the minutes are billed, a failing key is switched. */
class TranscriberTest {

    @TempDir
    Path tmp;

    private final CredentialService credentials = mock(CredentialService.class);
    private final CredentialService.Choice first = new CredentialService.Choice(new RunCredential("k1", null, "a", true));
    private final CredentialService.Choice second = new CredentialService.Choice(new RunCredential("k2", null, "b", true));

    @Test
    void aFailingKeyIsSwitchedAndTheResultIsTimedSubtitlesBilledOnThePerson() throws Exception {
        when(credentials.current("codex")).thenReturn(first);
        when(credentials.failover(eq("codex"), eq(first), any())).thenReturn(Optional.of(second));
        List<String> keysTried = new ArrayList<>();
        Transcriber.Api api = (credential, file, request) -> {
            keysTried.add(credential.id());
            if (credential.id().equals("k1")) {
                throw new Transcriber.ApiException("HTTP 401: invalid api key");
            }
            assertThat(request.language()).isEqualTo("zh");
            assertThat(request.model()).isEqualTo("whisper-1");
            return OpenAiTranscriptions.parse("""
                    {"duration": 90.5, "segments": [
                      {"start": 0.0, "end": 3.2, "text": " 大家好"},
                      {"start": 3.2, "end": 65.25, "text": "今天讲第二课"}]}""");
        };
        List<Double> billed = new ArrayList<>();
        Transcriber t = new Transcriber(credentials, api, null);
        t.setUsage(new UsageRecorder() {
            @Override public Double record(UsageContext c, String json) { return null; }
            @Override public void recordCost(UsageContext c, String model, double usd) { billed.add(usd); }
        });
        Path audio = Files.write(tmp.resolve("第02课.mp3"), new byte[]{1, 2, 3});

        Transcriber.Result r = t.transcribe(audio, "zh", new UsageContext("ada", "transcribe", null, "t1", null, "codex"));

        assertThat(keysTried).containsExactly("k1", "k2");
        assertThat(r.srt()).isEqualTo("1\n00:00:00,000 --> 00:00:03,200\n大家好\n\n2\n00:00:03,200 --> 00:01:05,250\n今天讲第二课\n\n");
        assertThat(r.text()).isEqualTo("大家好\n今天讲第二课\n");
        assertThat(billed).singleElement().satisfies(usd -> assertThat(usd).isCloseTo(90.5 / 60 * 0.006, within(1e-9)));
    }

    /** A file of Files the API takes as it is goes from here: no Worker, no workspace. */
    @Test
    void aStoredFileTheApiTakesAsItIsIsSentFromHere() throws Exception {
        when(credentials.current("codex")).thenReturn(first);
        List<String> sent = new ArrayList<>();
        Transcriber t = new Transcriber(credentials, (c, file, r) -> {
            sent.add(file.getFileName().toString());
            return OpenAiTranscriptions.parse("{\"duration\": 2, \"segments\": [{\"start\": 0, \"end\": 2, \"text\": \"好\"}]}");
        }, null);

        Transcriber.Result r = t.transcribeStored("会议.mp3", new java.io.ByteArrayInputStream(new byte[]{1, 2, 3}), null, null);

        assertThat(sent).containsExactly("会议.mp3");
        assertThat(r.text()).isEqualTo("好\n");
    }

    @Test
    void withoutFfmpegAFileTheApiCantTakeIsForTheUserToFixAndWithItItIsCutIntoPieces() throws Exception {
        Path big = tmp.resolve("long.mp3");
        try (var f = new java.io.RandomAccessFile(big.toFile(), "rw")) {
            f.setLength(26L * 1024 * 1024); // sparse: nothing is written
        }
        Transcriber without = new Transcriber(credentials, (c, f, r) -> { throw new AssertionError("not called"); }, null);
        assertThat(without.converts()).isFalse();
        assertThatThrownBy(() -> without.transcribe(big, null, null)).isInstanceOf(NeedsUserException.class)
                .hasMessageContaining("超过转写单次上限 24 MB").hasMessageContaining("装好 ffmpeg").hasMessageContaining("单声道 mp3");
        Path mov = Files.write(tmp.resolve("clip.mov"), new byte[]{1});
        assertThatThrownBy(() -> without.transcribe(mov, null, null)).isInstanceOf(NeedsUserException.class)
                .hasMessageContaining("不直接支持 .mov");

        when(credentials.current("codex")).thenReturn(first);
        List<Path> sent = new ArrayList<>();
        Ffmpeg fake = new Ffmpeg("/nowhere/ffmpeg") {
            @Override List<String> split(com.superagent.core.workspace.WorkspaceRef ws, String input, String dir, int seconds)
                    throws java.io.IOException {
                assertThat(seconds).isEqualTo(Transcriber.PIECE_SECONDS);
                assertThat(input).as("relative to the file's workspace").isEqualTo("long.mp3");
                assertThat(dir).as("cut beside it, in its workspace").startsWith(".transcribe-");
                Path there = Files.createDirectories(Path.of(ws.root()).resolve(dir));
                Files.write(there.resolve("part000.mp3"), new byte[]{1});
                Files.write(there.resolve("part001.mp3"), new byte[]{2});
                return List.of(dir + "/part000.mp3", dir + "/part001.mp3");
            }
        };
        Transcriber with = new Transcriber(credentials, (c, f, r) -> {
            sent.add(f.getFileName());
            return OpenAiTranscriptions.parse("{\"duration\": 1200, \"segments\": [{\"start\": 1.0, \"end\": 2.0, \"text\": \"段\"}]}");
        }, fake);
        assertThat(with.converts()).isTrue();

        Transcriber.Result r = with.transcribe(big, null, null);

        assertThat(sent).extracting(Path::toString).containsExactly("part000.mp3", "part001.mp3");
        assertThat(r.segments()).extracting(Transcriber.Segment::start).containsExactly(1.0, 1201.0);
        assertThat(r.seconds()).isEqualTo(2400.0);
        try (var left = Files.list(tmp)) {
            assertThat(left.map(f -> f.getFileName().toString())).as("the pieces are gone").noneMatch(f -> f.startsWith(".transcribe-"));
        }
    }

    @Test
    void managedCodexBlocksTranscriptionWithZeroOutbound() throws Exception {
        com.superagent.core.gateway.ModelRunLeaseService leases = mock(com.superagent.core.gateway.ModelRunLeaseService.class);
        when(leases.managed("codex")).thenReturn(true);
        List<String> called = new ArrayList<>();
        Transcriber t = new Transcriber(credentials, (c, f, r) -> {
            called.add(c.apiKey());
            return OpenAiTranscriptions.parse("{\"duration\": 1, \"segments\": []}");
        }, null);
        t.setModelRunLeases(leases);
        Path audio = Files.write(tmp.resolve("clip.mp3"), new byte[]{1});

        assertThatThrownBy(() -> t.transcribe(audio, null, null))
                .isInstanceOf(NeedsUserException.class)
                .hasMessageContaining("尚未接入模型网关");
        assertThat(called).isEmpty();

        assertThat(t.probe((c, m) -> called.add(c.apiKey())))
                .allSatisfy(p -> assertThat(p.ok()).isFalse());
        assertThat(called).isEmpty();
    }
}
