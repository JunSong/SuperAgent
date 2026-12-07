package com.superagent.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v0.4 §7: this Worker on an employee's own computer. Which it is, is decided here, not by the control plane: it was
 * bound with a binding code (marked in its data directory then). Such a Worker keeps runs and workspace calls to its
 * workspaces and the directories its owner allows ({@code SUPERAGENT_ALLOWED_DIRS}, separated like PATH), whatever it
 * is asked; and says in its heartbeat whether the computer is idle (no keyboard or mouse use for
 * {@code SUPERAGENT_IDLE_MINUTES}, default 10, and on mains power), where it can tell (macOS, Linux with X11).
 */
final class PersonalMachine {

    private static final Logger log = LoggerFactory.getLogger(PersonalMachine.class);
    static final String BINDING_PREFIX = "lwb_";
    private static final Pattern HID_IDLE = Pattern.compile("\"HIDIdleTime\"\\s*=\\s*(\\d+)");

    private PersonalMachine() {
    }

    /** Whether this is an employee's own computer: bound with a binding code now ({@code token}), or before. */
    static boolean personal(Path dataDir, String token) throws IOException {
        Path mark = dataDir.resolve("personal");
        if (token != null && token.strip().startsWith(BINDING_PREFIX) && !Files.exists(mark)) {
            Files.createDirectories(dataDir);
            Files.writeString(mark, "bound with a binding code: runs stay in the workspaces and the allowed directories\n");
        }
        return Files.exists(mark);
    }

    /** The directories its owner lets runs work in, besides the workspaces: absolute, normalized. */
    static List<Path> allowedDirs(String value) {
        List<Path> dirs = new ArrayList<>();
        if (value != null) {
            for (String d : value.split(Pattern.quote(File.pathSeparator))) {
                if (!d.isBlank()) {
                    dirs.add(Path.of(d.strip()).toAbsolutePath().normalize());
                }
            }
        }
        return List.copyOf(dirs);
    }

    /** Whether {@code path} is one of {@code roots} or under one. */
    static boolean within(Path path, List<Path> roots) {
        Path p = path.toAbsolutePath().normalize();
        return roots.stream().anyMatch(p::startsWith);
    }

    /** Idle now: no input for {@code after} and on mains power; null when this computer can't tell. */
    static Boolean idle(Duration after) {
        Duration since = sinceInput();
        Boolean mains = onMains();
        if (since == null || mains == null) {
            return null;
        }
        return mains && since.compareTo(after) >= 0;
    }

    static Duration idleAfter(String minutes) {
        try {
            return Duration.ofMinutes(minutes == null || minutes.isBlank() ? 10 : Math.max(1, Integer.parseInt(minutes.strip())));
        } catch (NumberFormatException e) {
            return Duration.ofMinutes(10);
        }
    }

    private static Duration sinceInput() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("mac")) {
            Matcher m = HID_IDLE.matcher(output("ioreg", "-c", "IOHIDSystem", "-d", "4"));
            return m.find() ? Duration.ofNanos(Long.parseLong(m.group(1))) : null;
        }
        if (os.contains("linux") && System.getenv("DISPLAY") != null) {
            String ms = output("xprintidle").strip();
            return ms.matches("\\d+") ? Duration.ofMillis(Long.parseLong(ms)) : null;
        }
        return null;
    }

    private static Boolean onMains() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("mac")) {
            String batt = output("pmset", "-g", "batt");
            return batt.contains("AC Power") ? Boolean.TRUE : batt.contains("Battery Power") ? Boolean.FALSE : null;
        }
        if (os.contains("linux")) {
            File[] supplies = new File("/sys/class/power_supply").listFiles();
            if (supplies == null || supplies.length == 0) {
                return true; // no battery: a desktop
            }
            boolean battery = false;
            for (File s : supplies) {
                String type = read(new File(s, "type"));
                if ("Mains".equals(type) && "1".equals(read(new File(s, "online")))) {
                    return true;
                }
                battery |= "Battery".equals(type);
            }
            return !battery;
        }
        return null;
    }

    private static String read(File f) {
        try {
            return Files.readString(f.toPath()).strip();
        } catch (IOException e) {
            return "";
        }
    }

    private static String output(String... command) {
        return MachineReport.output(java.util.List.of(command), java.time.Duration.ofSeconds(10));
    }

    static void announce(List<Path> roots) {
        log.info("an employee's own computer: runs and workspace calls stay in {}", roots);
    }
}
