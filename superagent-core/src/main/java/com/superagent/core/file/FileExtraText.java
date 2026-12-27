package com.superagent.core.file;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Extra text for a file the document reader cannot read — media transcribed to words. Implemented
 * by the module that owns the call (e.g. media transcription), so Files need not know it. Empty when the module does
 * not handle the file, the company switch is off, or nothing readable came out.
 */
public interface FileExtraText {

    /** Text of the file, whose content is at {@code content} (named with the file's original extension). */
    Optional<String> text(WorkFile file, Path content) throws IOException;
}
