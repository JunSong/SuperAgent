package com.superagent.media;

import com.superagent.core.error.NeedsUserException;
import com.superagent.core.process.LaunchSpec;
import com.superagent.core.process.LaunchedProcess;
import com.superagent.core.workspace.WorkspaceRef;
import com.superagent.runtime.process.Processes;
import com.superagent.runtime.workspace.Workspaces;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * ffmpeg on the machine a file is on (this server, or the Worker its workspace is on), to turn any audio or video into
 * mono mp3 pieces the transcription API takes: only the pieces travel, not the file.
 */
class Ffmpeg {

    /** A path on this server, or a name the Worker finds on its search path. */
    private final String exe;

    Ffmpeg(String exe) {
        this.exe = exe;
    }

    /**
     * Cuts {@code input} into pieces of {@code seconds} each, in {@code dir}; both relative to the workspace, on its
     * machine. The pieces, in order, relative to the workspace: 16 kHz mono mp3 at 48 kbit/s (about 7 MB for 20 min).
     */
    List<String> split(WorkspaceRef ws, String input, String dir, int seconds) throws IOException {
        Workspaces.files().mkdirs(ws, dir);
        LaunchedProcess p = Processes.launcher().launch(LaunchSpec.in(ws, List.of(exe, "-nostdin", "-loglevel", "error",
                        "-y", "-i", input, "-vn", "-ac", "1", "-ar", "16000", "-c:a", "libmp3lame", "-b:a", "48k",
                        "-f", "segment", "-segment_time", String.valueOf(seconds), "-reset_timestamps", "1",
                        dir + "/part%03d.mp3")).findCli(true).tracked(false).timeout(Duration.ofMinutes(30))
                // To a file, not a pipe: reading a pipe would block past the timeout.
                .stderr(LaunchSpec.Output.MERGE).stdoutFile(dir + "/ffmpeg.log"));
        p.stdin().close();
        try {
            if (!p.waitFor(Duration.ofMinutes(30))) {
                p.kill();
                throw new IllegalStateException("ffmpeg 处理这个文件超过了 30 分钟");
            }
        } catch (InterruptedException e) {
            p.kill();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        List<String> pieces = Workspaces.files().list(ws, dir).stream().filter(n -> n.startsWith("part")).sorted()
                .map(n -> dir + "/" + n).toList();
        if (p.exitCode() != 0 || pieces.isEmpty()) {
            String why = new String(Workspaces.files().read(ws, dir + "/ffmpeg.log"), StandardCharsets.UTF_8).strip();
            throw new NeedsUserException("ffmpeg 读不了这个文件，它可能不是音频或视频，或者已经损坏"
                    + (why.isEmpty() ? "" : "（" + (why.length() > 200 ? why.substring(why.length() - 200) : why) + "）")
                    + "。请换一个能播放的音频或视频文件，或者先转成单声道 mp3 再上传，然后回复「继续」");
        }
        return pieces;
    }
}
