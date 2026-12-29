package mx.quest.runway.ops.content;

import io.swagger.v3.oas.annotations.media.Schema;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import mx.quest.runway.authz.Permissions;
import mx.quest.runway.content.PagesContentSource;
import mx.quest.runway.i18n.SiteAwareMessageSource;
import mx.quest.runway.i18n.SiteMessagesStore;
import mx.quest.runway.log.SiteLogService;
import mx.quest.runway.ops.Caller;
import mx.quest.runway.ops.Mode;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.ops.OperationGuard;
import mx.quest.runway.site.Site;
import mx.quest.runway.site.SiteStore;
import mx.quest.runway.content.ContentChangedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

/**
 * A site's messages: the texts its templates show in each of its languages. What the site console's Messages screen and
 * the admin API's {@code /sites/{siteId}/messages} do. Every action needs {@code CONFIGURE_SITE}, and every change is
 * written to the site's audit log.
 */
@Service
public class MessageOperations {

    public static final String CHANGED = "messages.changed";

    /** How many values and removals one change may carry: room for a whole site's translation, but bounded. */
    public static final int MAX_EDITS = 100_000;

    private static final Logger log = LoggerFactory.getLogger(MessageOperations.class);

    private final OperationGuard guard;
    private final SiteStore sites;
    private final SiteMessagesStore store;
    private final SiteAwareMessageSource siteMessages;
    private final ApplicationEventPublisher events;
    private final SiteLogService siteLog;

    public MessageOperations(OperationGuard guard, SiteStore sites, SiteMessagesStore store,
                             SiteAwareMessageSource siteMessages, ApplicationEventPublisher events,
                             SiteLogService siteLog) {
        this.guard = guard;
        this.sites = sites;
        this.store = store;
        this.siteMessages = siteMessages;
        this.events = events;
        this.siteLog = siteLog;
    }

    /** One text in every language. */
    @Schema(name = "SiteMessage", description = "One text of the site, in each of its languages.")
    public record Message(
            @Schema(description = "The key templates name it by, as in `#{key}`.") String key,
            @Schema(description = "The text by language tag, the site's default language first; empty where that "
                    + "language has none.") Map<String, String> values) {
    }

    /** What a change did. */
    @Schema(name = "SiteMessagesChanged", description = "What the change did, or in a dry run would do. What was so "
            + "already is not counted.")
    public record Changed(@Schema(description = "How many texts, one per key and language, were set to something else "
            + "or cleared.") int values,
                          @Schema(description = "How many keys that existed were removed from every language.")
                          int removed) {
    }

    /** Every message, by key. */
    public List<Message> list(Caller caller, String siteId) {
        check(caller, siteId);
        return store.load(siteId, site(siteId).locales()).entrySet().stream()
                .map(e -> new Message(e.getKey(), e.getValue())).toList();
    }

    /**
     * Sets, clears and removes single texts; everything not named stays. Spaces around a key are not part of it. A
     * change of nothing writes no audit line.
     *
     * @param set    key → (language tag → text); a blank or {@code null} text clears that language only
     * @param remove keys to remove from every language
     * @throws OperationException {@code messages.invalid-locale} for a language the site does not have
     */
    public Changed edit(Caller caller, String siteId, Map<String, Map<String, String>> set, Set<String> remove,
                        Mode mode) {
        check(caller, siteId);
        List<Locale> locales = site(siteId).locales();
        Set<String> tags = locales.stream().map(Locale::toLanguageTag)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> removed = new LinkedHashSet<>();
        remove.forEach(key -> removed.add(key(key, "remove")));
        // By language, as the store takes them. A tag becomes part of a file name, so only the site's own pass.
        Map<String, Map<String, String>> byTag = new LinkedHashMap<>();
        set.forEach((sent, texts) -> {
            String key = key(sent, "set");
            if (removed.contains(key)) {
                throw invalid("messages.invalid", "`" + key + "` is both set and removed.", "remove");
            }
            texts.forEach((tag, text) -> {
                if (!tags.contains(tag)) {
                    throw new OperationException(Kind.INVALID, "messages.invalid-locale", "'" + tag + "' is not a "
                            + "language of this site: " + String.join(", ", tags) + ".", "set",
                            Map.of("locale", tag));
                }
                byTag.computeIfAbsent(tag, t -> new LinkedHashMap<>()).put(key, text == null ? "" : text);
            });
        });
        if (byTag.values().stream().mapToInt(Map::size).sum() + removed.size() > MAX_EDITS) {
            throw invalid("messages.too-many", "One change carries at most " + MAX_EDITS + " texts and removals.",
                    null);
        }
        SiteMessagesStore.Merged merged;
        try {
            merged = mode.applies() ? store.merge(siteId, locales, byTag, removed)
                    : store.previewMerge(siteId, locales, byTag, removed);
        } catch (IOException e) {
            throw new UncheckedIOException("saving the messages of " + siteId, e);
        }
        Changed changed = new Changed(merged.values(), merged.removed());
        if (mode.applies() && changed.values() + changed.removed() > 0) {
            announce(siteId);
            audit(caller, siteId, changed.values() + " set, " + changed.removed() + " removed");
        }
        return changed;
    }

    /**
     * Replaces every message with {@code grid}, as the console's form without JavaScript posts it.
     *
     * @param grid key → (language tag → text); a key left out is removed
     */
    public void replaceAll(Caller caller, String siteId, Map<String, Map<String, String>> grid) {
        check(caller, siteId);
        try {
            store.save(siteId, site(siteId).locales(), grid);
        } catch (IOException e) {
            throw new UncheckedIOException("saving the messages of " + siteId, e);
        }
        announce(siteId);
        audit(caller, siteId, "all " + grid.size() + " saved");
    }

    /** Refuses a caller that may not change messages, before anything is read from a request body. */
    public void check(Caller caller, String siteId) {
        guard.requireSite(caller, siteId);
        guard.requireAny(caller, Permissions.CONFIGURE_SITE);
    }

    /**
     * Makes the change visible: the texts are read again at the next render, and because any page's text may have
     * changed, the pages source announces a change of all of it, so the search index rebuilds.
     */
    private void announce(String siteId) {
        siteMessages.evictSite(siteId);
        try {
            events.publishEvent(new ContentChangedEvent(siteId, PagesContentSource.KEY, null));
        } catch (RuntimeException e) {
            // The save itself succeeded; an index that missed the change catches up at its freshness backstop.
            log.warn("messages of site '{}' saved, but the change announcement failed", siteId, e);
        }
    }

    private void audit(Caller caller, String siteId, String detail) {
        siteLog.auditNow(siteId, caller.auditActor(), CHANGED, caller.withAuditDetail(detail));
    }

    private Site site(String siteId) {
        return sites.find(siteId).orElseThrow(() -> new OperationException(Kind.NOT_FOUND, "site.not-found",
                "There is no site '" + siteId + "'."));
    }

    private static String key(String sent, String field) {
        if (sent.isBlank()) {
            throw invalid("messages.invalid", "A message needs a key.", field);
        }
        return sent.strip();
    }

    private static OperationException invalid(String code, String detail, String field) {
        return new OperationException(Kind.INVALID, code, detail, field, Map.of());
    }
}
