package com.superagent.api.worker;

import java.util.List;

/**
 * An employee's own computers as personal Workers, and whether their company lets them connect one. How long their
 * tasks wait for their computer to come online before running in the cloud: {@code offlineWaitMinutes}, their own
 * (null: the company's, {@code companyOfflineWaitMinutes}); 0 waits for good. {@code options}: each computer's, by id.
 *
 * <p>Connecting one (v0.4 §7): {@code downloadable} whether the Worker program can be downloaded here;
 * {@code controlUrl} this server's address as the company set it (null: the page's own); {@code clis} the CLIs the
 * company's models run on, and git, each with how to install it, for telling what a computer lacks.
 */
public record MyComputersDto(boolean allowed, List<WorkerDto> computers, Integer offlineWaitMinutes,
                             int companyOfflineWaitMinutes, java.util.Map<String, ComputerOptionsDto> options,
                             boolean downloadable, String controlUrl, List<Cli> clis) {

    /** A program runs need: {@code cli} as a computer reports it, its {@code name}, and how to install it. */
    public record Cli(String cli, String name, String install) {
    }
}
