package mx.quest.runway.site;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.YamlStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Reads (and writes) a site's <b>template parameters</b> ({@code sites/<id>/params.yml}): a flat
 * {@code key → value} map of static strings exposed to every page render as the {@code params} model
 * attribute, so a tenant template can read {@code ${params.key}} without editing markup. It is the site's
 * one place for values its templates need repeatedly — an analytics id, a contact address, a feature switch —
 * edited once instead of being scattered through pages.
 *
 * <p>The map is read on <b>every public page render</b> (the render model needs it), so it is cached per site; it is
 * read, changed and announced as {@link SiteSettingsFile} describes.
 *
 * <p><b>Tenant-scoped and fail-soft.</b> A site id resolves only its own {@code params.yml} through the
 * layout's {@linkplain StorageLayout#siteDir(String) safe-id} confinement, so one site can never read
 * another's file. A file that cannot be read never fails a page render: the last values read from it still apply, or
 * none when it was never read.
 *
 * <p><b>Static strings only.</b> Values are read as plain text (a YAML scalar — number, boolean or string —
 * is coerced to its string form; a nested map or list is rejected, as it could not be addressed as
 * {@code ${params.key}}). Dynamic values belong to template logic and the model the platform already
 * provides, never to tenant-authored expressions the platform evaluates. Since the render model exposes these
 * through Thymeleaf's default-escaping {@code ${...}}, a value is emitted as text, not markup.
 */
@Service
public class SiteParamsService {

    private final SiteSettingsFile<Map<String, String>> file;

    /** Without anyone to tell about a change (a tool or a test). */
    public SiteParamsService(StorageLayout layout, YamlStore store) {
        this(layout, store, event -> { });
    }

    @Autowired
    public SiteParamsService(StorageLayout layout, YamlStore store, ApplicationEventPublisher events) {
        this.file = new SiteSettingsFile<>("params.yml", layout, store, Map.of(), new ParamsFormat(), events);
    }

    /** The site's template parameters (cached; an empty immutable map when unset). */
    public Map<String, String> get(String siteId) {
        return file.get(siteId);
    }

    /**
     * Replaces the site's parameters. An empty map deletes the file (the "no parameters" state), so a cleared editor
     * does not leave an empty document.
     *
     * @throws IOException if the write (or delete) fails
     */
    public void save(String siteId, Map<String, String> params) throws IOException {
        update(siteId, now -> params);
    }

    /**
     * Changes the parameters as they are stored now ({@link SiteSettingsFile#update}).
     *
     * @param change gets the current parameters (immutable) and returns the new ones
     * @throws IOException if the write (or delete) fails
     */
    public SiteSettingsFile.Change<Map<String, String>> update(String siteId,
                                                               UnaryOperator<Map<String, String>> change)
            throws IOException {
        return file.change(siteId, now -> sanitize(change.apply(now)));
    }

    /** Evict the affected site's entry on any change of the site (delete, restore, reload, a peer's change). */
    @EventListener
    @Order(KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        file.onSiteChanged(event);
    }

    /** No parameters is no file. */
    private static final class ParamsFormat implements SiteSettingsFile.Format<Map<String, String>> {
        @Override
        public Optional<Map<String, String>> read(YamlStore yaml, Path file) throws IOException {
            // Read as a raw map: a hand-edited params.yml may carry scalar numbers/booleans; coerce to
            // strings and reject nesting, exactly as the values are addressed (${params.key}).
            return yaml.read(file, Map.class).map(raw -> sanitize((Map<?, ?>) raw));
        }

        @Override
        public void write(YamlStore yaml, Path file, Map<String, String> params) throws IOException {
            if (params.isEmpty()) {
                yaml.delete(file);
            } else {
                yaml.write(file, params);
            }
        }
    }

    /**
     * Coerces a raw parameter map to a flat {@code String → String} map: each key trimmed, blank-keyed
     * entries dropped, a {@code null} value coerced to the empty string, and a nested map/list value
     * rejected (it could not be a {@code ${params.key}} value). Insertion order is preserved and the result
     * is immutable and never {@code null}.
     */
    private static Map<String, String> sanitize(Map<?, ?> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            Object key = entry.getKey();
            if (key == null) {
                continue;
            }
            String trimmedKey = String.valueOf(key).trim();
            if (trimmedKey.isEmpty()) {
                continue;
            }
            Object value = entry.getValue();
            if (value instanceof Map || value instanceof Iterable) {
                throw new IllegalArgumentException(
                        "parameter '" + trimmedKey + "' must be a plain value (no nested maps/lists)");
            }
            clean.put(trimmedKey, value == null ? "" : String.valueOf(value));
        }
        return Collections.unmodifiableMap(clean);
    }
}
