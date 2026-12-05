package dev.vibe.launcher;

import dev.vibe.launcher.app.LauncherController;
import dev.vibe.launcher.core.AppLog;
import dev.vibe.launcher.core.AppPaths;
import dev.vibe.launcher.core.ErrorCode;
import dev.vibe.launcher.core.FileUtil;
import dev.vibe.launcher.core.Http;
import dev.vibe.launcher.core.I18n;
import dev.vibe.launcher.core.LauncherException;
import dev.vibe.launcher.core.Settings;
import dev.vibe.launcher.core.Text;
import dev.vibe.launcher.game.GameProfile;
import dev.vibe.launcher.minecraft.GameRuntime;
import dev.vibe.launcher.minecraft.LaunchCommand;
import dev.vibe.launcher.ui.LauncherFrame;
import dev.vibe.launcher.versions.VersionStore;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

/**
 * Vibe Launcher: installs, updates and starts the Vibe Forge 1.8.9 client.
 *
 * <p>The launcher downloads published Vibe JARs from the GitHub releases of {@code SkidderClub/Vibe},
 * prepares Minecraft 1.8.9, Forge and OptiFine once, and then starts the game
 * directly with its private Java 8 runtime. Vibe versions are managed locally
 * and can be switched from the Versions page. It never handles account
 * credentials: it reads names from Vibe's encrypted vault and tells Vibe which
 * account to use through a small bridge file.</p>
 */
public final class VibeLauncher {
    public static final String VERSION = "2.2.2";
    public static final String PRODUCT = "Vibe Launcher";
    public static final String OWNER = "SkidderClub";
    public static final String REPOSITORY = "Vibe";
    public static final String BRANCH = "main";
    public static final String REPOSITORY_URL = "https://github.com/" + OWNER + "/" + REPOSITORY;
    public static final String RELEASES_OWNER = OWNER;
    public static final String RELEASES_REPOSITORY = REPOSITORY;
    public static final String RELEASES_URL = "https://github.com/" + RELEASES_OWNER + "/" + RELEASES_REPOSITORY + "/releases";
    public static final String DISCORD_URL = "https://dsc.gg/vibe-skidder-club";

    private static FileLock instanceLock;

    private VibeLauncher() { }

    public static void main(String[] args) {
        System.setProperty("java.net.useSystemProxies", "true");
        System.setProperty("awt.useSystemAAFontSettings", "lcd");
        System.setProperty("swing.aatext", "true");
        System.setProperty("sun.java2d.uiScale.enabled", "true");
        if (GraphicsEnvironment.isHeadless()) {
            System.err.println(PRODUCT + " needs a desktop session (" + ErrorCode.NO_DESKTOP.id() + "). " + ErrorCode.NO_DESKTOP.englishTitle() + ".");
            System.exit(1);
        }
        Http.setUserAgent("VibeLauncher/" + VERSION + " (+" + REPOSITORY_URL + ")");
        final AppPaths paths = AppPaths.detect();
        final AppLog log = new AppLog(paths.logs());
        log.info(PRODUCT + " " + VERSION + " starting on Java " + System.getProperty("java.version") + ", " + System.getProperty("os.name")
                + " " + System.getProperty("os.arch") + "; data in " + paths.root());
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> log.error(ErrorCode.UNEXPECTED.id() + " Uncaught error on " + thread.getName(), error));

        // Headless verification mode: print the launch command without a window.
        if (Arrays.asList(args).contains("--dump-launch")) {
            System.exit(dumpLaunch(args, paths, log));
        }

        final Settings settings = new Settings(paths.settingsFile(), log);
        I18n.init(settings.language(), new GameProfile(paths.profile()).clientLanguage());

        // Without a writable data folder nothing can be installed; say so instead of failing later.
        IOException unwritable = checkWritable(paths);
        if (unwritable != null) {
            log.error(ErrorCode.DATA_FOLDER.id() + " The data folder " + paths.root() + " is not writable", unwritable);
            fatal(ErrorCode.DATA_FOLDER, I18n.t("The launcher cannot write to {0}.", paths.root()) + "\n" + Text.describe(unwritable));
            return;
        }

        boolean restarted = Arrays.asList(args).contains("--wait-for-lock");
        if (!acquireLock(paths, restarted ? 15000 : 0)) {
            log.info(ErrorCode.ALREADY_RUNNING.id() + " Another launcher is already running; exiting.");
            SwingUtilities.invokeLater(() -> {
                JOptionPane.showMessageDialog(null, I18n.t("Vibe Launcher is already open.") + " (" + ErrorCode.ALREADY_RUNNING.id() + ")\n\n"
                        + ErrorCode.ALREADY_RUNNING.hint(), PRODUCT, JOptionPane.INFORMATION_MESSAGE);
                System.exit(0);
            });
            return;
        }

        SwingUtilities.invokeLater(() -> {
            try {
                LauncherController controller = new LauncherController(paths, settings, log);
                LauncherFrame frame = new LauncherFrame(controller);
                frame.setVisible(true);
                controller.start(Arrays.asList(args).contains("--launcher-update-failed"),
                        Arrays.asList(args).contains("--launcher-updated"));
            } catch (RuntimeException | Error error) {
                log.error(ErrorCode.STARTUP_FAILED.id() + " The launcher could not start", error);
                fatal(ErrorCode.STARTUP_FAILED, Text.describe(error) + "\n" + I18n.t("Launcher log: {0}", log.file()));
            }
        });
    }

    /** Creates the data folder and writes a probe file; returns the failure, if any. */
    private static IOException checkWritable(AppPaths paths) {
        try {
            Files.createDirectories(paths.root());
            java.nio.file.Path probe = paths.root().resolve(".write-test");
            FileUtil.writeText(probe, "ok");
            Files.deleteIfExists(probe);
            return null;
        } catch (IOException error) {
            return error;
        } catch (RuntimeException error) {
            return new IOException(Text.describe(error), error);
        }
    }

    /** An error dialog for problems that stop the launcher before its window exists, then exit. */
    private static void fatal(final ErrorCode code, final String detail) {
        Runnable show = () -> {
            JOptionPane.showMessageDialog(null, code.heading() + "\n\n" + detail + "\n\n" + code.hint() + "\n\n" + I18n.t("Help: {0}", code.helpUrl()),
                    PRODUCT, JOptionPane.ERROR_MESSAGE);
            System.exit(1);
        };
        if (SwingUtilities.isEventDispatchThread()) show.run();
        else SwingUtilities.invokeLater(show);
    }

    /**
     * Headless {@code --dump-launch} mode: prints the exact java command the
     * launcher would start, in the same JSON shape as the Rust rewrite, so the
     * two launchers can be compared character by character.
     *
     * @return the process exit code
     */
    private static int dumpLaunch(String[] args, AppPaths paths, AppLog log) {
        List<String> options = Arrays.asList(args);
        try {
            Settings settings = new Settings(paths.settingsFile(), log);
            GameRuntime runtime = new GameRuntime(paths, log);
            String java8 = settings.java8Home();
            Path javaHome;
            if (!Text.blank(java8)) javaHome = Paths.get(java8);
            else if (Files.isDirectory(paths.runtimes().resolve("temurin-8"))) javaHome = paths.runtimes().resolve("temurin-8");
            else if (System.getenv("JAVA_HOME") != null) javaHome = Paths.get(System.getenv("JAVA_HOME"));
            else throw new LauncherException(ErrorCode.JAVA_BROKEN, "No Java 8 runtime found");
            String name = option(args, "--name");
            String uuid = option(args, "--uuid");
            int memory = settings.memoryMb();
            for (int i = 0; i < args.length - 1; i++) {
                if (args[i].equals("--memory")) memory = Integer.parseInt(args[i + 1]);
            }
            Path readyFile = paths.root().resolve("session.ready");
            LaunchCommand.Launch launch = runtime.launch(javaHome, memory, name, uuid, readyFile);
            if (options.contains("--json")) {
                StringBuilder out = new StringBuilder();
                out.append("{\n  \"command\": [\n");
                for (int i = 0; i < launch.command.size(); i++) {
                    out.append("    ").append(jsonString(launch.command.get(i)));
                    out.append(i + 1 < launch.command.size() ? "," : "").append("\n");
                }
                out.append("  ],\n  \"workDir\": ").append(jsonString(launch.workDir.toString())).append(",\n");
                out.append("  \"environment\": [\n");
                int index = 0;
                for (Map.Entry<String, String> entry : launch.environment.entrySet()) {
                    out.append("    {\n      \"key\": ").append(jsonString(entry.getKey()));
                    out.append(",\n      \"value\": ").append(jsonString(entry.getValue())).append("\n    }");
                    out.append(++index < launch.environment.size() ? "," : "").append("\n");
                }
                out.append("  ]\n}");
                System.out.println(out);
            } else {
                StringBuilder line = new StringBuilder();
                for (String part : launch.command) {
                    if (line.length() > 0) line.append(' ');
                    line.append(part.contains(" ") ? "\"" + part + "\"" : part);
                }
                System.out.println(line);
                for (Map.Entry<String, String> entry : launch.environment.entrySet()) {
                    System.out.println("env " + entry.getKey() + "=" + entry.getValue());
                }
                System.out.println("dir " + launch.workDir);
            }
            return 0;
        } catch (Exception error) {
            System.err.println("dump-launch failed: " + Text.describe(error));
            return 1;
        }
    }

    /** The value after {@code flag}, or "" when absent. */
    private static String option(String[] args, String flag) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals(flag)) return args[i + 1];
        }
        return "";
    }

    /** A JSON string literal, escaping what serde_json escapes. */
    private static String jsonString(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c == '\n') out.append("\\n");
            else if (c == '\r') out.append("\\r");
            else if (c == '\t') out.append("\\t");
            else if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    /** One launcher per data folder: two would update and build the same checkout at once. */
    private static boolean acquireLock(AppPaths paths, long waitMillis) {
        long deadline = System.currentTimeMillis() + waitMillis;
        try {
            Files.createDirectories(paths.root());
            @SuppressWarnings("resource")
            FileChannel channel = new RandomAccessFile(paths.lockFile().toFile(), "rw").getChannel();
            while (true) {
                try {
                    instanceLock = channel.tryLock();
                } catch (OverlappingFileLockException ignored) {
                    instanceLock = null;
                }
                if (instanceLock != null) return true;
                if (System.currentTimeMillis() >= deadline) {
                    channel.close();
                    return false;
                }
                Thread.sleep(250);
            }
        } catch (IOException error) {
            // Without a lock file the launcher still works; it just cannot detect a second copy.
            return true;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
