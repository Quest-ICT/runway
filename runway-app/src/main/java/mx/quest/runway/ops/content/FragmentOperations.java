package mx.quest.runway.ops.content;

import io.swagger.v3.oas.annotations.media.Schema;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.content.ContentChangedEvent;
import mx.quest.runway.content.PagesContentSource;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.ops.Patch;
import mx.quest.runway.page.FragmentException;
import mx.quest.runway.page.FragmentTemplates;
import mx.quest.runway.page.FragmentTemplates.FragmentInfo;
import mx.quest.runway.page.MasterTemplates;
import mx.quest.runway.page.PageScaffold;
import mx.quest.runway.page.PageStore;
import mx.quest.runway.storage.PathSafety;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * A site's fragments: the shared templates its pages are built from (masters included), and its own error pages. What
 * the site console's Fragments screens and the admin API's {@code /sites/{siteId}/fragments} do. Every action needs
 * {@code CONFIGURE_SITE}, and every change is written to the site's audit log.
 */
@Service
public class FragmentOperations {

    public static final String CREATED = "fragment.created";
    public static final String SAVED = "fragment.saved";
    public static final String DELETED = "fragment.deleted";

    private static final Logger log = LoggerFactory.getLogger(FragmentOperations.class);

    private final OperationGuard guard;
    private final FragmentTemplates fragments;
    private final MasterTemplates masters;
    private final PageStore pages;
    private final SiteLogService siteLog;
    private final ApplicationEventPublisher events;
    /** Held while a change is checked and written, so an edit never overwrites one made since it was read. */
    private final Object[] locks = Stream.generate(Object::new).limit(64).toArray();

    public FragmentOperations(OperationGuard guard, FragmentTemplates fragments, MasterTemplates masters,
                              PageStore pages, SiteLogService siteLog, ApplicationEventPublisher events) {
        this.guard = guard;
        this.fragments = fragments;
        this.masters = masters;
        this.pages = pages;
        this.siteLog = siteLog;
        this.events = events;
    }

    /** One fragment in the list. */
    @Schema(name = "FragmentSummary", description = "One fragment or error page, as the list shows it.")
    public record FragmentSummary(
            @Schema(description = "Its name: `_` and a word for a fragment, `_` and an HTTP status for an error page.")
            String name,
            @Schema(description = "`fragment` or `error-page`.") String kind,
            @Schema(description = "Whether it has template logic (`.th.xml`).") boolean hasLogic,
            @Schema(description = "The size of its HTML source, in bytes.") long size,
            @Schema(description = "When its HTML source last changed.") Instant modified) {

        static FragmentSummary of(FragmentInfo info) {
            return new FragmentSummary(info.name(), kindOf(info.name()), info.hasLogic(), info.size(),
                    Instant.ofEpochMilli(info.modified()));
        }
    }

    /** One fragment with its sources. */
    @Schema(name = "FragmentDetail", description = "One fragment or error page with its sources.")
    public record FragmentDetail(
            @Schema(description = "Its name.") String name,
            @Schema(description = "`fragment` or `error-page`.") String kind,
            @Schema(description = "Identifies exactly these sources. An edit must send it back, and is refused when "
                    + "they have changed since. `null` in a dry run.", nullable = true) String fingerprint,
            @Schema(description = "The HTML source.") String html,
            @Schema(description = "The template logic that goes with it; `null` when it has none.", nullable = true)
            String thxml,
            @Schema(description = "The ids of the pages that use it as their master template; empty for a caller "
                    + "without `EDIT_PAGES` or `DISABLE_PAGES`, which may not list the site's pages. Pages can also "
                    + "include a fragment from their own logic; those are not listed.") List<String> masterOf,
            @Schema(description = "How many pages use it as their master template.") int masterOfCount) {
    }

    /** The fragments, then the error pages, each by name. */
    public List<FragmentSummary> list(Caller caller, String siteId) {
        check(caller, siteId);
        return Stream.concat(fragments.list(siteId).stream(), fragments.errorPages(siteId).stream())
                .map(FragmentSummary::of).toList();
    }

    /** One fragment or error page. */
    public FragmentDetail get(Caller caller, String siteId, String name) {
        check(caller, siteId);
        return locked(siteId, name, () -> read(caller, siteId, name));
    }

    /** Creates a fragment; a name that exists is refused. */
    public FragmentDetail create(Caller caller, String siteId, String name, String html, String thxml, Mode mode) {
        check(caller, siteId);
        if (!FragmentTemplates.isFragmentName(name) || name.length() > PathSafety.MAX_NAME_LENGTH) {
            throw refuse(new FragmentException("unsafe-name", ""));
        }
        return add(caller, siteId, name, html == null ? "" : html, thxml, mode);
    }

    /**
     * Creates the site's page for an error status from its {@code _master} (a plain page when it has none), with
     * starter text in English.
     *
     * @param status an HTTP status from 400 to 599
     */
    public FragmentDetail createErrorPage(Caller caller, String siteId, String status, Mode mode) {
        check(caller, siteId);
        String name = "_" + (status == null ? "" : status.trim());
        if (!FragmentTemplates.isErrorPageName(name)) {
            throw refuse(new FragmentException("bad-status", ""));
        }
        PageScaffold.Scaffold source = errorPage(siteId, Integer.parseInt(name.substring(1)));
        return add(caller, siteId, name, source.html(), source.thxml(), mode);
    }

    private FragmentDetail add(Caller caller, String siteId, String name, String html, String thxml, Mode mode) {
        return changed(siteId, name, mode, () -> {
            if (exists(siteId, name)) {
                throw refuse(new FragmentException("already-exists", ""));
            }
            if (!mode.applies()) {
                return candidate(caller, siteId, name, html, thxml);
            }
            write(siteId, name, html, thxml);
            audit(caller, siteId, CREATED, name);
            return read(caller, siteId, name);
        });
    }

    /**
     * Changes a fragment's sources; visitors see it at the next page load, on every page that uses it.
     *
     * @param fingerprint the fingerprint read with the sources; {@code null} from the console, whose editor replaces
     *                    both sources with what it shows
     * @throws OperationException {@code fragment.changed} when the sources are no longer those
     */
    public FragmentDetail edit(Caller caller, String siteId, String name, Patch<String> html, Patch<String> thxml,
                               String fingerprint, Mode mode) {
        check(caller, siteId);
        if (fingerprint == null && caller instanceof Caller.Token) {
            throw new OperationException(Kind.INVALID, "fragment.fingerprint-required", "Send the `fingerprint` you "
                    + "read with the fragment, so a change made since is not overwritten.", "fingerprint", Map.of());
        }
        if (html.set() && html.value() == null) {
            throw new OperationException(Kind.INVALID, "fragment.html-required", "`html` cannot be null. Leave it out "
                    + "to keep the fragment's HTML, or send an empty string to empty it.", "html", Map.of())
                    .withConsoleMessage("op.fragments.error.html-required");
        }
        return changed(siteId, name, mode, () -> {
            FragmentDetail now = read(caller, siteId, name);
            if (fingerprint != null && !fingerprint.equals(now.fingerprint())) {
                throw new OperationException(Kind.CONFLICT, "fragment.changed", "The fragment has changed since you "
                        + "read it. Read it again, and make the change on what you get.", "fingerprint", Map.of())
                        .withConsoleMessage("op.fragments.error.changed");
            }
            String newHtml = html.or(now.html());
            String newLogic = thxml.or(now.thxml());
            if (!mode.applies()) {
                return candidate(caller, siteId, name, newHtml, newLogic);
            }
            write(siteId, name, newHtml, newLogic);
            audit(caller, siteId, SAVED, name);
            return read(caller, siteId, name);
        });
    }

    /** Deletes a fragment or error page; answers what it was. */
    public FragmentDetail delete(Caller caller, String siteId, String name, Mode mode) {
        check(caller, siteId);
        return changed(siteId, name, mode, () -> {
            FragmentDetail was = read(caller, siteId, name);
            if (mode.applies()) {
                if (FragmentTemplates.isErrorPageName(name)) {
                    fragments.deleteErrorPage(siteId, name);
                } else {
                    fragments.delete(siteId, name);
                }
                audit(caller, siteId, DELETED, name);
            }
            return was;
        });
    }

    /** Reads the site's templates from disk again, for a change made outside Runway. */
    public void reload(Caller caller, String siteId, String name) {
        check(caller, siteId);
        if (!exists(siteId, name)) {
            throw refuse(new FragmentException("no-such-fragment", ""));
        }
        fragments.reload(siteId, name);
        announce(siteId);
    }

    /** Refuses a caller that may not change fragments, before anything is read from a request body. */
    public void check(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    // --- internals ----------------------------------------------------------------------------------

    private boolean exists(String siteId, String name) {
        return FragmentTemplates.isErrorPageName(name) ? fragments.errorPageExists(siteId, name)
                : fragments.exists(siteId, name);
    }

    private FragmentDetail read(Caller caller, String siteId, String name) {
        if (!exists(siteId, name)) {
            throw refuse(new FragmentException("no-such-fragment", ""));
        }
        boolean error = FragmentTemplates.isErrorPageName(name);
        String html = (error ? fragments.readErrorPageHtml(siteId, name) : fragments.readHtml(siteId, name))
                .orElse("");
        String thxml = (error ? fragments.readErrorPageLogic(siteId, name) : fragments.readLogic(siteId, name))
                .orElse(null);
        return detail(caller, siteId, name, fingerprint(html, thxml), html, thxml);
    }

    private FragmentDetail candidate(Caller caller, String siteId, String name, String html, String thxml) {
        return detail(caller, siteId, name, null, html, thxml == null || thxml.isBlank() ? null : thxml);
    }

    private FragmentDetail detail(Caller caller, String siteId, String name, String fingerprint, String html,
                                  String thxml) {
        List<String> carried = pages.findAll(siteId).stream().filter(p -> name.equals(p.template()))
                .map(p -> p.slug()).toList();
        // The ids of pages, drafts among them, are for those who may list the pages; the number is for everyone.
        boolean named = guard.may(caller, Permissions.EDIT_PAGES) || guard.may(caller, Permissions.DISABLE_PAGES);
        return new FragmentDetail(name, kindOf(name), fingerprint, html, thxml, named ? carried : List.of(),
                carried.size());
    }

    /** {@link #locked}, then, for a change that was made to a fragment, its announcement once the lock is free. */
    private FragmentDetail changed(String siteId, String name, Mode mode, Supplier<FragmentDetail> action) {
        FragmentDetail result = locked(siteId, name, action);
        if (mode.applies() && !FragmentTemplates.isErrorPageName(name)) { // nothing includes an error page
            announce(siteId);
        }
        return result;
    }

    /**
     * Any page's text may have changed with a fragment, so the pages source announces a change of all of it: the search
     * index is built again and plugins hear of it, here and on the other nodes, as after a change of the messages.
     */
    private void announce(String siteId) {
        try {
            events.publishEvent(new ContentChangedEvent(siteId, PagesContentSource.KEY, null));
        } catch (RuntimeException e) {
            // The save itself succeeded; an index that missed the change sees it by the templates' fingerprint.
            log.warn("a fragment of site '{}' changed, but the announcement failed", siteId, e);
        }
    }

    private void write(String siteId, String name, String html, String thxml) {
        if (FragmentTemplates.isErrorPageName(name)) {
            fragments.saveErrorPage(siteId, name, html, thxml);
        } else {
            fragments.save(siteId, name, html, thxml);
        }
    }

    private void audit(Caller caller, String siteId, String action, String name) {
        siteLog.auditNow(siteId, caller.auditActor(), action, caller.withAuditDetail(name));
    }

    private <T> T locked(String siteId, String name, Supplier<T> action) {
        synchronized (locks[Math.floorMod((siteId + "|" + name).hashCode(), locks.length)]) {
            return action.get();
        }
    }

    private static String kindOf(String name) {
        return FragmentTemplates.isErrorPageName(name) ? "error-page" : "fragment";
    }

    private static String fingerprint(String html, String thxml) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String source : new String[] {html, thxml == null ? "" : thxml}) {
                byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
                digest.update((bytes.length + ":").getBytes(StandardCharsets.UTF_8));
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static OperationException refuse(FragmentException e) {
        String key = "op.fragments.error." + e.code();
        return (switch (e.code()) {
            case "already-exists" -> new OperationException(Kind.CONFLICT, "fragment.already-exists",
                    "The site already has a fragment or error page with that name.");
            case "bad-status" -> new OperationException(Kind.INVALID, "fragment.invalid-status",
                    "`status` is an HTTP error status, 400 to 599.", "status", Map.of());
            case "no-such-fragment" -> new OperationException(Kind.NOT_FOUND, "fragment.not-found",
                    "The site has no fragment or error page with that name.");
            default -> new OperationException(Kind.INVALID, "fragment.unsafe-name", "A fragment's name is `_`, a "
                    + "letter or digit, then letters, digits, `.`, `_` or `-`; `_` and digits alone is an error "
                    + "page. It has at most " + PathSafety.MAX_NAME_LENGTH + " characters.", "name", Map.of());
        }).withConsoleMessage(key);
    }

    private PageScaffold.Scaffold errorPage(String siteId, int status) {
        String[] text = starterText(status);
        String content = "  <h1>" + text[0] + "</h1>\n  <p>" + text[1] + "</p>\n"
                + "  <p><a href=\"/\">" + text[2] + "</a></p>\n";
        return masters.readHtml(siteId, "_master")
                .map(master -> PageScaffold.fromMaster(master, status + " " + text[0], content))
                .orElseGet(() -> new PageScaffold.Scaffold("<!DOCTYPE html>\n<html>\n<head>\n<meta charset=\"utf-8\">"
                        + "\n<title>" + status + " " + text[0] + "</title>\n</head>\n<body>\n<main>\n" + content
                        + "</main>\n</body>\n</html>\n", null));
    }

    /**
     * Starter heading, sentence and home-link text for an error page, in plain English for the site manager to
     * rewrite in the site's own words and languages (they are the site's content, not console text).
     */
    private static String[] starterText(int status) {
        return switch (status) {
            case 404 -> new String[] {"Page not found",
                    "The page you are looking for is not here. It may have moved, or the address may be mistyped.",
                    "Go to the home page"};
            case 410 -> new String[] {"Page removed", "This page has been removed and is not coming back.",
                    "Go to the home page"};
            case 403 -> new String[] {"Access denied", "You do not have access to this page.", "Go to the home page"};
            case 500 -> new String[] {"Something went wrong",
                    "We could not show this page. Please try again in a few minutes.", "Go to the home page"};
            default -> {
                HttpStatus known = HttpStatus.resolve(status);
                yield new String[] {known == null ? "Error" : known.getReasonPhrase(),
                        "This page cannot be shown right now.", "Go to the home page"};
            }
        };
    }
}
