package mx.quest.runway.site;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import mx.quest.runway.event.HostWriteScope;
import mx.quest.runway.event.KernelEventOrder;
import mx.quest.runway.platform.PlatformSettings.EmbedHost;
import mx.quest.runway.platform.PlatformSettingsStore;
import mx.quest.runway.storage.PathSafety;
import mx.quest.runway.storage.StorageLayout;
import mx.quest.runway.storage.Yaml;
import mx.quest.runway.storage.YamlStore;
import mx.quest.runway.web.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

/**
 * Which of the operator's approved embed hosts ({@link EmbedHost}) a site has switched on for its own public pages,
 * kept in {@code sites/<id>/csp.yml}, and what that adds to each Content Security Policy directive.
 *
 * <p><b>The operator's list always decides.</b> A site's file names host ids; only ids the operator still approves
 * count, with the directives the operator allows them. So withdrawing an approval takes effect on every site at
 * once, and a restored or imported backup that names other ids widens nothing.
 */
@Service
public class SiteCspService {

    private static final Logger log = LoggerFactory.getLogger(SiteCspService.class);
    private static final String FILE = "csp.yml";

    /**
     * What {@code csp.yml} holds.
     *
     * @param hosts  the chosen host ids
     * @param strict whether the site's public pages get the strict policy (absent: {@code false})
     */
    public record SiteCsp(List<String> hosts, Boolean strict) {

        static final SiteCsp NONE = new SiteCsp(null, null);

        public SiteCsp {
            hosts = hosts == null ? List.of() : List.copyOf(hosts);
            strict = Boolean.TRUE.equals(strict);
        }
    }

    /** The file as a person may have written it: anything goes, and each setting is read on its own. */
    record Raw(Object hosts, Object strict) {
    }

    /** What was read, and when to read again if that failed ({@code null}: it did not). */
    private record Loaded(SiteCsp value, Long retryAt) {
    }

    /** How long an unreadable file is left alone before the next try. */
    private static final long RETRY_NANOS = 5_000_000_000L;
    /** The most that is read of a file that is not valid YAML. */
    private static final int MAX_BROKEN_BYTES = 64 * 1024;

    private final StorageLayout layout;
    private final YamlStore yaml;
    private final PlatformSettingsStore platform;
    private final ApplicationEventPublisher events;
    private final Map<String, Loaded> stored = new ConcurrentHashMap<>();
    /** The last value read without error, for when the file cannot be read: a strict site stays strict. */
    private final Map<String, SiteCsp> lastGood = new ConcurrentHashMap<>();
    /** What was last logged about a site's file, so that it is said once and not at every try. */
    private final Map<String, String> reported = new ConcurrentHashMap<>();

    public SiteCspService(StorageLayout layout, YamlStore yaml, PlatformSettingsStore platform,
                          ApplicationEventPublisher events) {
        this.layout = layout;
        this.yaml = yaml;
        this.platform = platform;
        this.events = events;
    }

    /** The host ids the site has switched on, as stored (some may no longer be approved). */
    public List<String> chosen(String siteId) {
        return stored(siteId).hosts();
    }

    /**
     * Whether the site's public pages get the strict policy: only its own origin and the approved hosts it switched on,
     * no inline styles, always enforced.
     */
    public boolean strict(String siteId) {
        return stored(siteId).strict();
    }

    /** Whether the site's file is there but cannot be read; what was last read from it then still holds. */
    public boolean unreadable(String siteId) {
        return PathSafety.isSafeId(siteId) && loaded(siteId).retryAt() != null;
    }

    private SiteCsp stored(String siteId) {
        return PathSafety.isSafeId(siteId) ? loaded(siteId).value() : SiteCsp.NONE;
    }

    private Loaded loaded(String siteId) {
        Loaded now = stored.computeIfAbsent(siteId, this::load);
        if (now.retryAt() != null && System.nanoTime() - now.retryAt() >= 0) {
            stored.remove(siteId, now);
            now = stored.computeIfAbsent(siteId, this::load);
        }
        return now;
    }

    /** The approved hosts the site has switched on, in the operator's order. */
    public List<EmbedHost> active(String siteId) {
        Set<String> ids = new LinkedHashSet<>(chosen(siteId));
        if (ids.isEmpty()) {
            return List.of();
        }
        return platform.hosts().embeds().stream().filter(host -> ids.contains(host.id())).toList();
    }

    /**
     * What the site's choices add to each directive: directive → sources, in the operator's order. Empty when the
     * site has switched nothing on (then its pages get the platform policy unchanged). Never {@code script-src}: which
     * hosts a site takes scripts from is the operator's to assign, whatever an embed host in a hand-edited file says.
     */
    public Map<String, List<String>> additions(String siteId) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (EmbedHost host : active(siteId)) {
            for (String directive : host.directives()) {
                out.computeIfAbsent(directive, d -> new ArrayList<>()).add(host.source());
            }
        }
        return out;
    }

    /**
     * Saves the site's choice. Ids the operator does not approve are dropped, so the file only ever names hosts that
     * existed when it was saved.
     */
    public void save(String siteId, List<String> hostIds) {
        Set<String> approved = new LinkedHashSet<>();
        platform.hosts().embeds().forEach(host -> approved.add(host.id()));
        List<String> keep = (hostIds == null ? List.<String>of() : hostIds).stream()
                .filter(approved::contains).distinct().toList();
        change(siteId, current -> new SiteCsp(keep, current.strict()));
    }

    /** Switches the strict policy on or off, from the next page on. */
    public void saveStrict(String siteId, boolean strict) {
        change(siteId, current -> new SiteCsp(current.hosts(), strict));
    }

    /**
     * Changes one of the two settings in the file as it is now, so the other is kept, and tells the site's caches and the
     * other nodes of a cluster. A file that cannot be read is first kept beside the new one.
     */
    private void change(String siteId, UnaryOperator<SiteCsp> change) {
        synchronized (this) {
            stored.remove(siteId);
            try {
                if (unreadable(siteId)) {
                    log.warn("{} of site '{}' could not be read; it is kept as {}", FILE, siteId,
                            yaml.setAside(file(siteId)).getFileName());
                }
                SiteCsp next = change.apply(stored(siteId));
                yaml.write(file(siteId), next);
                lastGood.put(siteId, next); // known without reading it back, should the file break before that
            } catch (IOException e) {
                throw new UncheckedIOException("could not save " + FILE + " for site " + siteId, e);
            } finally {
                stored.remove(siteId);
            }
        }
        try (HostWriteScope scope = HostWriteScope.enter()) {
            events.publishEvent(new SiteChangedEvent(siteId, SiteChangedEvent.Kind.UPDATED));
        }
    }

    /** Any change of the site, a reload of its files included, re-reads the file. */
    @EventListener
    @Order(KernelEventOrder.STORES)
    public void onSiteChanged(SiteChangedEvent event) {
        if (event.siteId() != null) {
            stored.remove(event.siteId());
            if (event.isWholesaleReplacement() || event.kind() == SiteChangedEvent.Kind.CREATED) {
                lastGood.remove(event.siteId()); // another site's content now
            }
        }
    }

    private Loaded load(String siteId) {
        Path file = file(siteId);
        try {
            SiteCsp value = yaml.read(file, Raw.class).map(raw -> parse(siteId, raw)).orElse(SiteCsp.NONE);
            return good(siteId, value);
        } catch (IOException | RuntimeException e) {
            List<String> lines = linesOf(file);
            if (lines != null && lines.stream().allMatch(line -> line.isBlank() || line.strip().startsWith("#"))) {
                return good(siteId, SiteCsp.NONE); // emptied, or all commented out: YAML calls that no document
            }
            SiteCsp last = lastGood.get(siteId);
            // Never read before (a start with a broken file): the strict policy must not vanish over a typo elsewhere.
            SiteCsp value = last != null ? last : new SiteCsp(null, lines != null && saysStrict(lines));
            String problem = LogSafe.value(e.toString(), 500);
            if (!problem.equals(reported.put(siteId, problem))) {
                log.warn("could not read {} for site '{}': {}; its pages get {}", FILE, siteId, problem,
                        value.strict() ? "the strict policy" : "the platform policy");
            }
            return new Loaded(value, System.nanoTime() + RETRY_NANOS);
        }
    }

    /**
     * Reads each setting for itself. {@code strict} is off when it is absent or says so in any of YAML's ways; any other
     * word counts as on, with a warning: a typo must not weaken the policy of a site that asked for it.
     */
    private static SiteCsp parse(String siteId, Raw raw) {
        List<String> hosts = switch (raw.hosts()) {
            case List<?> list -> list.stream().filter(Objects::nonNull).map(String::valueOf).toList();
            case String one -> List.of(one);
            case null, default -> List.of();
        };
        String strict = word(raw.strict());
        if (!saysNo(strict) && !Set.of("true", "yes", "on", "1").contains(strict)) {
            log.warn("unknown strict value '{}' in {} of site '{}': the site gets the strict policy (use true or false)",
                    LogSafe.value(strict, 100), FILE, siteId);
        }
        return new SiteCsp(hosts, !saysNo(strict));
    }

    /**
     * Whether a site with {@code csp} as its {@code csp.yml} gets the strict policy: what {@link #strict} would answer
     * for a file it reads for the first time. A restore compares the site's file and the backup's with it.
     *
     * @param csp the file's content; {@code null} or empty when there is none (then: no)
     */
    public static boolean asksForStrict(byte[] csp) {
        if (csp == null || csp.length == 0) {
            return false;
        }
        try {
            Raw raw = Yaml.read(new ByteArrayInputStream(csp), Raw.class);
            return raw != null && !saysNo(word(raw.strict()));
        } catch (RuntimeException unreadable) {
            try {
                return saysStrict(linesOf(new ByteArrayInputStream(csp)));
            } catch (IOException impossible) {
                throw new UncheckedIOException(impossible); // the bytes are in memory
            }
        }
    }

    private static String word(Object value) {
        return value == null ? "" : String.valueOf(value).trim().toLowerCase(Locale.ROOT);
    }

    private static boolean saysNo(String value) {
        return Set.of("", "false", "no", "off", "0", "null", "~").contains(value);
    }

    /** Whether a line of a file that is not valid YAML sets {@code strict} to anything but no. */
    private static boolean saysStrict(List<String> lines) {
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0 && unquoted(line.substring(0, colon)).equals("strict")) {
                String value = line.substring(colon + 1);
                int comment = value.indexOf('#');
                return !saysNo(unquoted(comment >= 0 ? value.substring(0, comment) : value));
            }
        }
        return false;
    }

    private static String unquoted(String text) {
        String t = text.strip().toLowerCase(Locale.ROOT);
        return t.length() >= 2 && (t.charAt(0) == '"' || t.charAt(0) == '\'') && t.charAt(t.length() - 1) == t.charAt(0)
                ? t.substring(1, t.length() - 1).strip() : t;
    }

    /** The start of the file, line by line, in whatever encoding it is; {@code null} when it cannot be read at all. */
    private static List<String> linesOf(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            return linesOf(in);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static List<String> linesOf(InputStream in) throws IOException {
        String text = new String(in.readNBytes(MAX_BROKEN_BYTES), StandardCharsets.ISO_8859_1);
        return (text.startsWith("\u00ef\u00bb\u00bf") ? text.substring(3) : text).lines().toList(); // a UTF-8 BOM
    }

    private Loaded good(String siteId, SiteCsp value) {
        lastGood.put(siteId, value);
        reported.remove(siteId);
        return new Loaded(value, null);
    }

    private Path file(String siteId) {
        return layout.siteDir(PathSafety.requireSafeId(siteId)).resolve(FILE);
    }
}
