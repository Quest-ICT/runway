package mx.quest.runway.twofactor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.UnaryOperator;
import mx.quest.runway.storage.MalformedYamlException;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Reads and changes {@link SignInSettings}. Not cached: they are read when someone signs in and on the settings screens,
 * and another node of a cluster may have written them. A file of their own, so that a release that does not know them
 * leaves them alone.
 */
@Component
public class SignInSettingsStore {

    public static final String FILE = "sign-in.yml";
    private static final Logger log = LoggerFactory.getLogger(SignInSettingsStore.class);

    private final StorageLayout layout;
    private final YamlStore yaml;

    public SignInSettingsStore(StorageLayout layout, YamlStore yaml) {
        this.layout = Objects.requireNonNull(layout, "layout");
        this.yaml = Objects.requireNonNull(yaml, "yaml");
    }

    public SignInSettings platform() {
        return read(layout.external().resolve(FILE));
    }

    public SignInSettings site(String siteId) {
        return read(layout.siteDir(siteId).resolve(FILE));
    }

    /** Whether an account that signs in to {@code siteId}'s console must have a second factor. */
    public boolean requiredOn(String siteId) {
        return platform().requiredOnSites() || site(siteId).required();
    }

    public synchronized SignInSettings changePlatform(UnaryOperator<SignInSettings> change) throws IOException {
        return change(layout.external().resolve(FILE), change);
    }

    public synchronized SignInSettings changeSite(String siteId, UnaryOperator<SignInSettings> change) throws IOException {
        return change(layout.siteDir(siteId).resolve(FILE), change);
    }

    /** Whether the settings of {@code siteId}, or the platform's for {@code null}, can be read; the strict ones apply if not. */
    public boolean readable(String siteId) {
        try {
            yaml.read((siteId == null ? layout.external() : layout.siteDir(siteId)).resolve(FILE), SignInSettings.class);
            return true;
        } catch (IOException damaged) {
            return false;
        }
    }

    private SignInSettings change(Path file, UnaryOperator<SignInSettings> change) throws IOException {
        SignInSettings before;
        boolean readable = true;
        try {
            before = yaml.read(file, SignInSettings.class).orElse(SignInSettings.NONE);
        } catch (MalformedYamlException damaged) { // the person sees what applies, and saves over it
            before = SignInSettings.STRICT;
            readable = false;
        }
        SignInSettings after = change.apply(before);
        if (!Files.isDirectory(file.getParent())) {
            throw new IOException("the site is gone"); // never bring a deleted site's folder back
        }
        if (!readable) {
            log.warn("{} could not be read; it is kept as {}", file, yaml.setAside(file).getFileName());
        }
        if (!readable || !after.equals(before)) {
            yaml.write(file, after);
        }
        return after;
    }

    private SignInSettings read(Path file) {
        try {
            return yaml.read(file, SignInSettings.class).orElse(SignInSettings.NONE);
        } catch (IOException unreadable) {
            log.warn("{} cannot be read, so a second factor is required and asked for at every sign-in: {}", file,
                    unreadable.toString());
            return SignInSettings.STRICT;
        }
    }
}
