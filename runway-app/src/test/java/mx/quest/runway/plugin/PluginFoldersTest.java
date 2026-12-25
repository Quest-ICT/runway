package mx.quest.runway.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Whatever step of a plugin change fails, and at whatever step the server stops, a whole version of the plugin is
 * there afterwards: at once after a failure, after the next start's recovery otherwise. Tried at <b>every</b> step, with
 * a filesystem that renames the plugin's folder and with one that cannot (a container image's), where it is copied.
 */
class PluginFoldersTest {

    private static final Map<String, String> V1 = Map.of("plugin.yml", "id: p\nversion: 1.0.0\n", "p.jar", "one",
            "lib/a.jar", "a1", "lib/only-old.jar", "x");
    private static final Map<String, String> V2 = Map.of("plugin.yml", "id: p\nversion: 2.0.0\n", "p.jar", "two!",
            "lib/a.jar", "a2", "static/only-new.css", "y");

    /** The server is gone: nothing after this step reaches the disk. */
    private static final class Stopped extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** The real disk until step {@link #at}, which stops the server, fails once, or fails with every later step. */
    private static final class Faulty implements PluginFolders.Disk {

        enum Fault { STOP, FAIL_ONCE, FAIL_ON }

        private final Path target;
        private final boolean renames;
        private final int at;
        private final Fault fault;
        private int step;

        Faulty(Path target, boolean renames, int at, Fault fault) {
            this.target = target;
            this.renames = renames;
            this.at = at;
            this.fault = fault;
        }

        private void step() throws IOException {
            int now = step++;
            if (now == at || (now > at && fault != Fault.FAIL_ONCE)) {
                if (fault == Fault.STOP) {
                    throw new Stopped();
                }
                throw new IOException("step " + now + " failed");
            }
        }

        boolean reached() {
            return step > at;
        }

        @Override
        public void rename(Path from, Path to) throws IOException {
            step();
            if (!renames && (from.equals(target) || to.equals(target))) {
                throw new AtomicMoveNotSupportedException(from.toString(), to.toString(), "another filesystem");
            }
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        }

        @Override
        public void copy(Path from, Path to) throws IOException {
            try {
                step();
            } catch (Stopped | IOException cut) {
                Files.writeString(to, "ha"); // half of it was written
                throw cut;
            }
            Files.copy(from, to, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.REPLACE_EXISTING);
        }

        @Override
        public void createDirectories(Path directory) throws IOException {
            step();
            Files.createDirectories(directory);
        }

        @Override
        public void delete(Path path) throws IOException {
            step();
            Files.deleteIfExists(path);
        }
    }

    private static void write(Path folder, Map<String, String> files) throws IOException {
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path path = folder.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.getValue());
        }
    }

    /** The files of {@code folder} by relative name; empty when there is none. */
    private static Map<String, String> read(Path folder) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (Files.isDirectory(folder)) {
            try (var walk = Files.walk(folder)) {
                for (Path file : walk.filter(Files::isRegularFile).toList()) {
                    files.put(folder.relativize(file).toString(), Files.readString(file));
                }
            }
        }
        return files;
    }

    private static void install(PluginFolders folders, Path root, Path content) {
        Path work = folders.open(root, "p");
        try {
            folders.stage(content, work);
            folders.swapIn(work, root.resolve("p"));
        } finally {
            folders.close(work);
        }
    }

    /** One change made with a fault at step 0, 1, 2, … until it runs through; {@code check} after each. */
    private interface Trial {
        void run(Path root, PluginFolders faulty, Faulty.Fault fault, String step) throws IOException;
    }

    private static void atEveryStep(Path tmp, Trial trial) throws IOException {
        for (boolean renames : new boolean[] {true, false}) {
            for (Faulty.Fault fault : Faulty.Fault.values()) {
                int at = 0;
                for (boolean reached = true; reached; at++) {
                    String step = (renames ? "rename" : "copy") + "-" + fault + "-" + at;
                    Path root = Files.createDirectories(tmp.resolve(step).resolve("plugins"));
                    Faulty disk = new Faulty(root.resolve("p"), renames, at, fault);
                    trial.run(root, new PluginFolders(disk), fault, step);
                    reached = disk.reached();
                }
                assertThat(at).as("steps tried").isGreaterThan(renames ? 4 : 12);
            }
        }
    }

    @Test
    void anUpgradeFailedOrCutAtAnyStepLeavesOneWholeVersion(@TempDir Path tmp) throws IOException {
        atEveryStep(tmp, (root, faulty, fault, step) -> {
            write(root.resolve("p"), V1);
            Path content = root.resolveSibling("upload");
            write(content, V2);
            boolean refused = false;
            try {
                install(faulty, root, content);
            } catch (UncheckedIOException e) {
                refused = true;
            } catch (Stopped e) {
                // the next start is below
            }
            if (fault == Faulty.Fault.FAIL_ONCE) {
                assertThat(read(root.resolve("p"))).as(step + ", at once").isEqualTo(refused ? V1 : V2);
            }
            new PluginFolders().recover(root);
            assertThat(read(root.resolve("p"))).as(step + ", after the next start").isIn(V1, V2);
            if (refused) {
                assertThat(read(root.resolve("p"))).as(step + " was refused").isEqualTo(V1);
            }
            new PluginFolders().recover(root);
            assertThat(read(root.resolve("p"))).as(step + ", after one more").isIn(V1, V2);
        });
    }

    @Test
    void anUninstallFailedOrCutAtAnyStepLeavesThePluginWholeOrGone(@TempDir Path tmp) throws IOException {
        atEveryStep(tmp, (root, faulty, fault, step) -> {
            write(root.resolve("p"), V1);
            boolean refused = false;
            boolean stopped = false;
            try {
                faulty.remove(root, "p", root.resolve("p"));
            } catch (UncheckedIOException e) {
                refused = true;
            } catch (Stopped e) {
                stopped = true;
            }
            if (fault == Faulty.Fault.FAIL_ONCE) {
                assertThat(read(root.resolve("p"))).as(step + ", at once").isEqualTo(refused ? V1 : Map.of());
            }
            new PluginFolders().recover(root);
            if (refused) {
                assertThat(read(root.resolve("p"))).as(step + " was refused").isEqualTo(V1);
            } else if (stopped) {
                assertThat(read(root.resolve("p"))).as(step).isIn(V1, Map.of());
            } else {
                assertThat(root.resolve("p")).as(step).doesNotExist();
            }
            // What the uninstall left behind must not come back over a later install.
            write(root.resolve("p"), V2);
            Map<String, String> reinstalled = read(root.resolve("p"));
            new PluginFolders().recover(root);
            assertThat(read(root.resolve("p"))).as(step + ", reinstalled").isEqualTo(reinstalled);
        });
    }

    @Test
    void aFirstInstallCutAtAnyStepIsWholeOrNoPlugin(@TempDir Path tmp) throws IOException {
        atEveryStep(tmp, (root, faulty, fault, step) -> {
            Path content = root.resolveSibling("upload");
            write(content, V2);
            try {
                install(faulty, root, content);
            } catch (UncheckedIOException | Stopped e) {
                // below
            }
            new PluginFolders().recover(root);
            if (Files.exists(root.resolve("p/plugin.yml"))
                    && Files.readString(root.resolve("p/plugin.yml")).startsWith("id:")) {
                assertThat(read(root.resolve("p"))).as(step).isEqualTo(V2);
            }
        });
    }

    /** A file that can never be deleted: the parts already deleted come back beside it. */
    @Test
    void aFolderThatCannotBeDeletedIsMadeWholeAgain(@TempDir Path root) throws IOException {
        write(root.resolve("p"), V1);
        Path content = root.resolveSibling(root.getFileName() + "-upload");
        write(content, V2);
        Path stuck = root.resolve("p/lib/a.jar");
        PluginFolders folders = new PluginFolders(new PluginFolders.Disk() {
            private final Faulty copying = new Faulty(root.resolve("p"), false, Integer.MAX_VALUE,
                    Faulty.Fault.FAIL_ONCE);

            @Override
            public void rename(Path from, Path to) throws IOException {
                copying.rename(from, to);
            }

            @Override
            public void copy(Path from, Path to) throws IOException {
                if (to.equals(stuck)) {
                    throw new AccessDeniedException(to.toString());
                }
                copying.copy(from, to);
            }

            @Override
            public void createDirectories(Path directory) throws IOException {
                copying.createDirectories(directory);
            }

            @Override
            public void delete(Path path) throws IOException {
                if (path.equals(stuck)) {
                    throw new AccessDeniedException(path.toString());
                }
                copying.delete(path);
            }
        });
        assertThatThrownBy(() -> install(folders, root, content)).isInstanceOf(UncheckedIOException.class);
        assertThat(read(root.resolve("p"))).isEqualTo(V1);
        assertThatThrownBy(() -> folders.remove(root, "p", root.resolve("p")))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(read(root.resolve("p"))).isEqualTo(V1);
        assertThat(root.resolve(PluginFolders.WORK_DIR)).doesNotExist();
    }
}
