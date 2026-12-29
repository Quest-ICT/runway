package mx.quest.runway.ops.pages;

import java.util.function.Supplier;
import mx.quest.runway.editorial.EditorialException;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.ops.OperationException.Kind;
import mx.quest.runway.page.PageAuthoringException;
import mx.quest.runway.page.ScratchUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Turns the page services' own refusals into {@link OperationException}s, keeping the console's messages. */
final class PageRefusals {

    private static final Logger log = LoggerFactory.getLogger(PageRefusals.class);

    private PageRefusals() {
    }

    /** Runs {@code action}, translating the page and editorial services' refusals. */
    static <T> T translate(Supplier<T> action) {
        try {
            return action.get();
        } catch (PageAuthoringException e) {
            throw authoring(e);
        } catch (EditorialException e) {
            throw editorial(e);
        } catch (ScratchUnavailableException e) {
            log.error("a page could not be rendered: its files could not be written", e);
            throw refuse(Kind.UNAVAILABLE, "storage.unavailable", "The server could not write the temporary files it "
                    + "renders a page from; its disk may be full. This says nothing about the page. Tell whoever runs "
                    + "the server, and try again later.", "op.pages.error.storage");
        }
    }

    private static OperationException authoring(PageAuthoringException e) {
        String key = "op.pages.error." + e.code();
        return switch (e.code()) {
            case "no-such-page" -> notFound(key);
            case "no-tenancy" -> refuse(Kind.NOT_FOUND, "site.not-found", "There is no such site.", key);
            case "already-exists" -> refuse(Kind.CONFLICT, "page.already-exists",
                    "The site already has a page with that id.", key);
            case "path-collision" -> refuse(Kind.CONFLICT, "page.path-collision",
                    "Another published page answers at the same address: " + e.getMessage() + ".", key);
            case "review-pending" -> refuse(Kind.CONFLICT, "page.review-pending", "The page has pending review work. "
                    + "Approve it, or withdraw it, before renaming the page.", key);
            case "missing-master" -> refuse(Kind.UNPROCESSABLE, "page.missing-master",
                    "The master template does not exist on this site: " + e.getMessage() + ".", key);
            case "unsafe-slug" -> refuse(Kind.INVALID, "page.unsafe-slug",
                    "A page id is letters, digits, `.`, `_` and `-`, starting with a letter or digit.", key);
            case "reserved-slug" -> refuse(Kind.INVALID, "page.reserved-slug",
                    "Ids that start with `rw-preview-` are reserved.", key);
            case "unsafe-path" -> refuse(Kind.INVALID, "page.unsafe-path", "A page path starts with `/`, has no "
                    + "`//` or `..`, and is not one that Runway keeps for itself, such as `/static` or `/__admin`.", key);
            case "unsafe-master" -> refuse(Kind.INVALID, "page.unsafe-master",
                    "That is not the name of a master template; master names start with `_`.", key);
            default -> refuse(Kind.INVALID, "page." + e.code(), "The page was refused: " + e.getMessage() + ".", key);
        };
    }

    private static OperationException editorial(EditorialException e) {
        String key = "op.review.error." + e.code();
        return switch (e.code()) {
            case "no-such-page" -> notFound(key);
            case "needs-approval" -> refuse(Kind.FORBIDDEN, "page.needs-approval", "This site reviews pages before "
                    + "they are published: publishing needs `APPROVE_PAGES`. Submit the page for review instead.", key);
            case "not-reviewed" -> refuse(Kind.CONFLICT, "page.not-reviewed",
                    "This site does not review pages, so there is nothing to submit to.", key);
            case "nothing-to-review" -> refuse(Kind.CONFLICT, "page.nothing-to-review",
                    "The page is published and has no pending changes.", key);
            case "not-in-review" -> refuse(Kind.CONFLICT, "page.not-in-review",
                    "Nothing is waiting for review on that page.", key);
            case "changed" -> refuse(Kind.CONFLICT, "page.changed", "The content is not what `fingerprint` "
                    + "identifies: someone changed it since. Read it again before deciding.", key);
            case "note-required" -> new OperationException(Kind.INVALID, "page.note-required",
                    "Say in `note` what the editor needs to change.", "note", java.util.Map.of())
                    .withConsoleMessage(key);
            default -> refuse(Kind.CONFLICT, "page." + e.code(), "The page was refused: " + e.getMessage() + ".", key);
        };
    }

    /** An edit made from content that is no longer there: nothing was written. */
    static OperationException changed() {
        return new OperationException(Kind.CONFLICT, "page.changed", "The page has changed since you read it. "
                + "Read it again, and make the change on what you get.", "fingerprint", java.util.Map.of())
                .withConsoleMessage("op.pages.error.changed");
    }

    static OperationException notFound(String consoleKey) {
        return refuse(Kind.NOT_FOUND, "page.not-found", "The site has no page with that id.", consoleKey);
    }

    static OperationException refuse(Kind kind, String code, String detail, String consoleKey) {
        return new OperationException(kind, code, detail).withConsoleMessage(consoleKey);
    }
}
