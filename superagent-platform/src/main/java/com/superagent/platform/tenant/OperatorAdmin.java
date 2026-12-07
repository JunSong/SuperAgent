package com.superagent.platform.tenant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * On the first start, the platform operator's admin (it manages the platform's Workers) is made, and its password put in
 * a file only the server's user can read, never in the log: sign in as organization {@code superagent}, username
 * {@code superagent}, change the password, then delete the file.
 */
@Component
public class OperatorAdmin implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(OperatorAdmin.class);

    private final OrganizationService organizations;
    private final Path passwordFile;

    public OperatorAdmin(OrganizationService organizations,
                         @Value("${superagent.operator.password-file:./data/operator-admin-password}") String passwordFile) {
        this.organizations = organizations;
        this.passwordFile = Path.of(passwordFile).toAbsolutePath().normalize();
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        var password = organizations.ensureOperator();
        if (password.isPresent()) {
            write(passwordFile, password.get());
            log.warn("the platform operator's admin was created (organization superagent, username superagent): its password "
                    + "is in {}. Sign in, change it, then delete that file", passwordFile);
        }
    }

    static void write(Path file, String password) throws IOException {
        Files.createDirectories(file.getParent());
        Files.deleteIfExists(file);
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
        }
        Files.writeString(file, password + "\n", StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING);
    }
}
