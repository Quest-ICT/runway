package mx.quest.runway.plugin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import mx.quest.runway.storage.PathSafety;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Puts a plugin's folder in place and takes it away, so that a whole version of it always exists somewhere, whatever
 * fails and wherever a stop cuts the change.
 *
 * <h2>The work folder</h2>
 * Each change works in a folder of its own, {@code <plugins root>/.installing/<id>@<time>-<random>/}. The loader and
 * the plugins screen look only at folders that hold a {@code plugin.yml}, so they never see it. Because it sits under
 * the same root, putting a version in place is normally two renames. What it holds says how far the change got:
 *
 * <table>
 *   <caption>The parts of a work folder</caption>
 *   <tr><td>{@code new}</td><td>the version to install</td></tr>
 *   <tr><td>{@code old}</td><td>the version an install replaces, <b>whole</b></td></tr>
 *   <tr><td>{@code removing}</td><td>the version an uninstall takes away, <b>whole</b></td></tr>
 *   <tr><td>{@code part}</td><td>a copy being made: never whole, never used</td></tr>
 *   <tr><td>{@code gone}</td><td>a version no longer needed: being deleted</td></tr>
 * </table>
 *
 * <p>A copy or a deletion can be cut half way, a rename cannot. So a copy is made as {@code part} and renamed once it is
 * whole, and a whole copy is renamed to {@code gone} before it is deleted: {@code old} and {@code removing} are whole
 * whenever they exist.
 *
 * <h2>Unfinished changes</h2>
 * An install is unfinished while {@code old} and {@code new} both exist: the rename that puts the new version in
 * place takes {@code new} away, and where it has to be copied instead, {@code old} is retired once the copy is whole.
 * An uninstall is unfinished while {@code removing} and the plugin's own folder both exist. The plugin's folder may
 * then be anything (gone, partly deleted, partly written), and {@link #recover} puts the kept version back over it. It
 * runs at the next start, before the plugins are read, and before each install.
 */
final class PluginFolders {

    private static final Logger log = LoggerFactory.getLogger(PluginFolders.class);

    /** The work folder under the plugins root. */
    static final String WORK_DIR = ".installing";
    private static final String NEW = "new";
    private static final String OLD = "old";
    private static final String REMOVING = "removing";
    private static final String PART = "part";
    private static final String GONE = "gone";
    private static final String DESCRIPTOR = "plugin.yml";
    /** What releases up to 1.5.0 named the folder they staged an install in, beside the plugin's own. */
    private static final String OLD_STAGING_SUFFIX = ".installing";
    /** How old a work folder nobody finished must be before it is deleted: another node may be using a newer one. */
    private static final Duration STALE = Duration.ofHours(1);

    /** The single steps on disk; a test replaces them to fail or to stop at any one of them. */
    interface Disk {

        /** Renames, or throws {@link AtomicMoveNotSupportedException} where the filesystem cannot. */
        void rename(Path from, Path to) throws IOException;

        /** Copies one file, or a link as a link, replacing what is there. */
        void copy(Path from, Path to) throws IOException;

        void createDirectories(Path directory) throws IOException;

        void delete(Path path) throws IOException;
    }

    private static final Disk REAL = new Disk() {
        @Override
        public void rename(Path from, Path to) throws IOException {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        }

        @Override
        public void copy(Path from, Path to) throws IOException {
            Files.copy(from, to, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES,
                    StandardCopyOption.REPLACE_EXISTING);
        }

        @Override
        public void createDirectories(Path directory) throws IOException {
            Files.createDirectories(directory);
        }

        @Override
        public void delete(Path path) throws IOException {
            Files.deleteIfExists(path);
        }
    };

    private final Disk disk;

    PluginFolders() {
        this(REAL);
    }

    PluginFolders(Disk disk) {
        this.disk = disk;
    }

    /** A new, empty work folder for a change of the plugin {@code id}. */
    Path open(Path root, String id) {
        Path work = root.resolve(WORK_DIR).resolve(PathSafety.requireSafeId(id) + "@" + System.currentTimeMillis()
                + "-" + UUID.randomUUID().toString().substring(0, 8));
        for (int attempt = 1;; attempt++) {
            try {
                disk.createDirectories(work);
                return work;
            } catch (NoSuchFileException parentGone) {
                // Another change just deleted the empty parent folder: create it again.
                if (attempt == 5) {
                    throw new UncheckedIOException("creating " + work, parentGone);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("creating " + work, e);
            }
        }
    }

    /** Moves {@code content} into {@code work} as the version to install, and returns where it is. */
    Path stage(Path content, Path work) {
        Path staged = work.resolve(NEW);
        try {
            try {
                disk.rename(content, staged);
            } catch (IOException anotherFilesystem) {
                copyTree(content, staged);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("copying the plugin to " + staged, e);
        }
        return staged;
    }

    /**
     * Puts the version staged in {@code work} at {@code target}. When that fails, the replaced version is back there;
     * if even that fails, {@code work} keeps it whole for {@link #recover}.
     */
    void swapIn(Path work, Path target) {
        Path staged = work.resolve(NEW);
        boolean replacing = exists(target);
        boolean copied = false;
        try {
            if (replacing) {
                setAside(target, work, OLD);
            }
            try {
                disk.rename(staged, target);
            } catch (AtomicMoveNotSupportedException notARename) {
                copyTree(staged, target);
                copied = true;
            }
            if (replacing) {
                try {
                    disk.rename(work.resolve(OLD), work.resolve(GONE)); // from here on the new version counts
                } catch (IOException e) {
                    if (copied) {
                        throw e; // both versions are still in the work folder: this is not finished
                    }
                    log.warn("could not retire {}: {}", work.resolve(OLD), e.toString());
                }
            }
        } catch (IOException e) {
            UncheckedIOException failed = new UncheckedIOException("putting the plugin in place at " + target, e);
            if (!replacing) {
                deleteQuietly(target); // what was copied of a first install is of no use
            } else if (OLD.equals(unfinished(work))) {
                undo(work, OLD, target, failed);
            } // else the replaced version was never touched
            throw failed;
        }
    }

    /** Takes the plugin {@code id}'s {@code folder} away whole, or leaves it whole and throws. */
    void remove(Path root, String id, Path folder) {
        Path work = open(root, id);
        try {
            try {
                setAside(folder, work, REMOVING);
            } catch (IOException e) {
                UncheckedIOException failed = new UncheckedIOException("removing " + folder, e);
                if (exists(work.resolve(REMOVING))) {
                    undo(work, REMOVING, folder, failed);
                }
                throw failed;
            }
            retire(work, REMOVING);
        } finally {
            close(work);
        }
    }

    /**
     * Moves {@code folder} to {@code work/<name>}. Where it cannot be renamed (a container image's folder, say) it is
     * copied, and deleted only once the copy is whole; when the deletion fails, both exist and this throws.
     */
    private void setAside(Path folder, Path work, String name) throws IOException {
        try {
            disk.rename(folder, work.resolve(name));
        } catch (AtomicMoveNotSupportedException notARename) {
            copyTree(folder, work.resolve(PART));
            disk.rename(work.resolve(PART), work.resolve(name));
            deleteTree(folder);
        }
    }

    /** {@link #restore} after a failure; when it fails too, the version stays in {@code work} and says so. */
    private void undo(Path work, String name, Path target, UncheckedIOException failed) {
        try {
            restore(work, name, target);
        } catch (IOException | UncheckedIOException again) {
            log.error("could not put the plugin back at {}; a whole copy is kept in {} and is put back at the next "
                    + "start", target, work.resolve(name), again);
            failed.addSuppressed(again);
        }
    }

    /** Makes {@code target} the version kept in {@code work/<name>}, whatever is there now, and retires the copy. */
    private void restore(Path work, String name, Path target) throws IOException {
        Path kept = work.resolve(name);
        boolean moved = false;
        if (!exists(target)) {
            try {
                disk.rename(kept, target);
                moved = true;
            } catch (AtomicMoveNotSupportedException notARename) {
                // copied below
            }
        }
        if (!moved) {
            copyTree(kept, target);
            pruneTo(kept, target);
            disk.rename(kept, work.resolve(GONE));
        }
    }

    /** Deletes what {@code target} holds and {@code kept} does not. */
    private void pruneTo(Path kept, Path target) throws IOException {
        for (Path each : tree(target)) {
            if (!exists(kept.resolve(target.relativize(each).toString()))) {
                deleteTree(each);
            }
        }
    }

    private void retire(Path work, String name) {
        try {
            disk.rename(work.resolve(name), work.resolve(GONE));
        } catch (IOException e) {
            log.warn("could not retire {}: {}", work.resolve(name), e.toString()); // recover() does
        }
    }

    /**
     * Deletes a work folder; one that keeps a version for {@link #recover} stays. A failure is only logged, since the
     * change itself is done: the leftover is deleted later.
     */
    void close(Path work) {
        if (unfinished(work) == null) {
            deleteQuietly(work);
        }
        Path parent = work.getParent();
        if (Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            try {
                disk.delete(parent); // only when empty
            } catch (IOException inUse) {
                // another change is working there, or a leftover waits
            }
        }
    }

    /**
     * Finishes what a stopped server left: an unfinished change gets the kept version back in place, work folders
     * nobody finished are deleted, and so is the staging folder an earlier release left beside a whole plugin. Never
     * throws: a start must not fail for it.
     */
    void recover(Path root) {
        if (root == null || !Files.isDirectory(root)) {
            return;
        }
        for (Path work : children(root.resolve(WORK_DIR))) {
            try {
                recoverOne(root, work);
            } catch (IOException | RuntimeException e) {
                log.error("could not finish the plugin change left in {}", work, e);
            }
        }
        for (Path folder : children(root)) {
            String name = folder.getFileName().toString();
            if (name.endsWith(OLD_STAGING_SUFFIX) && !name.equals(WORK_DIR)) {
                clearOldStaging(root, name.substring(0, name.length() - OLD_STAGING_SUFFIX.length()));
            }
        }
    }

    private void recoverOne(Path root, Path work) throws IOException {
        String id = pluginOf(work);
        String kept = unfinished(work);
        if (kept != null) {
            restore(work, kept, root.resolve(id));
            log.warn("a change of plugin '{}' was interrupted: the version it had is back in place", id);
            close(work);
            return;
        }
        if (exists(work.resolve(REMOVING))) {
            retire(work, REMOVING); // finished; a later install of the plugin must not make it look cut
        }
        if (startedBefore(work, System.currentTimeMillis() - STALE.toMillis())) {
            close(work);
        }
    }

    /**
     * Deletes {@code <id>.installing}, where releases up to 1.5.0 staged an install and which one cut in the middle left
     * behind, when the plugin itself is whole. Otherwise it may hold the only copy there is, and stays.
     */
    void clearOldStaging(Path root, String id) {
        Path leftover = root.resolve(id + OLD_STAGING_SUFFIX);
        if (!PathSafety.isSafeId(id) || !Files.isDirectory(leftover, LinkOption.NOFOLLOW_LINKS)
                || !isPlugin(root.resolve(id), id) || isPlugin(leftover, id + OLD_STAGING_SUFFIX)) {
            return;
        }
        log.info("deleting {}, left by an interrupted install of an earlier release", leftover);
        deleteQuietly(leftover);
    }

    /** Whether {@code folder} holds a valid descriptor of the plugin {@code id}. */
    private static boolean isPlugin(Path folder, String id) {
        try (var in = Files.newInputStream(folder.resolve(DESCRIPTOR))) {
            PluginDescriptor descriptor = PluginDescriptor.read(in);
            descriptor.validate();
            return id.equals(descriptor.id());
        } catch (IOException | RuntimeException notOne) {
            return false;
        }
    }

    /** The part of {@code work} that holds the version to put back, or {@code null} when its change is finished. */
    private static String unfinished(Path work) {
        String id = pluginOf(work);
        if (id == null) {
            return null;
        }
        if (exists(work.resolve(OLD)) && exists(work.resolve(NEW))) {
            return OLD;
        }
        return exists(work.resolve(REMOVING)) && exists(work.getParent().resolveSibling(id)) ? REMOVING : null;
    }

    /** The plugin a work folder is about, from its name; {@code null} for a folder that is none of ours. */
    private static String pluginOf(Path work) {
        String name = work.getFileName().toString();
        int at = name.lastIndexOf('@');
        String id = at < 0 ? null : name.substring(0, at);
        return PathSafety.isSafeId(id) ? id : null;
    }

    private static boolean startedBefore(Path work, long limit) {
        String name = work.getFileName().toString();
        String time = name.substring(name.lastIndexOf('@') + 1);
        int dash = time.indexOf('-');
        try {
            return Long.parseLong(dash < 0 ? time : time.substring(0, dash)) < limit;
        } catch (NumberFormatException notOurs) {
            return false;
        }
    }

    // ---- trees --------------------------------------------------------------------------------------------

    private static boolean exists(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static List<Path> children(Path directory) {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.sorted().toList();
        } catch (IOException | UncheckedIOException e) {
            log.warn("could not read {}: {}", directory, e.toString());
            return List.of();
        }
    }

    /** {@code path} and everything under it, parents first; links are not followed. */
    private static List<Path> tree(Path path) throws IOException {
        try (Stream<Path> walk = Files.walk(path)) {
            return walk.sorted().toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * Copies {@code from} over {@code to}, leaving alone the files that are the same already (a folder that cannot be
     * written may still hold them). The descriptor goes last: a folder without one is no plugin, so a first install cut
     * here is not loaded half there.
     */
    private void copyTree(Path from, Path to) throws IOException {
        List<Path> all = new ArrayList<>(tree(from));
        Path descriptor = from.resolve(DESCRIPTOR);
        if (all.remove(descriptor)) {
            all.add(descriptor);
        }
        for (Path source : all) {
            Path destination = to.resolve(from.relativize(source).toString());
            boolean there = exists(destination);
            if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
                if (there && !Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)) {
                    disk.delete(destination);
                    there = false;
                }
                if (!there) {
                    disk.createDirectories(destination);
                }
            } else if (!there || !sameFile(source, destination)) {
                if (there && Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)) {
                    deleteTree(destination);
                }
                disk.copy(source, destination);
            }
        }
    }

    private static boolean sameFile(Path a, Path b) throws IOException {
        return Files.isRegularFile(a, LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(b, LinkOption.NOFOLLOW_LINKS)
                && Files.mismatch(a, b) == -1;
    }

    /** Deletes a tree; a link is deleted, never followed. */
    private void deleteTree(Path path) throws IOException {
        if (!exists(path)) {
            return;
        }
        for (Path each : tree(path).stream().sorted(Comparator.reverseOrder()).toList()) {
            disk.delete(each);
        }
    }

    /** {@link #deleteTree} for what is no longer needed: a failure is only logged. */
    void deleteQuietly(Path path) {
        try {
            deleteTree(path);
        } catch (IOException | RuntimeException e) {
            log.warn("could not delete {}: {}", path, e.toString());
        }
    }
}
