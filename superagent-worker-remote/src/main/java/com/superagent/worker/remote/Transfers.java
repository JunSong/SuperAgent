package com.superagent.worker.remote;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;

/**
 * One-time HTTP slots for a large file between the control plane and a Worker, instead of carrying it in a message.
 * Each slot is for one Worker of the current company, works once, and expires within minutes.
 */
public interface Transfers {

    /** A path the Worker GETs {@code content} from. */
    String offer(String worker, InputStream content);

    /** A path the Worker PUTs a file to, and the file once it has. */
    Incoming expect(String worker);

    interface Incoming {
        String url();

        /** The file as it arrived (removed once the stream is closed). */
        InputStream await(Duration limit) throws IOException;
    }
}
