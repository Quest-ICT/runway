package mx.quest.runway.quality;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import mx.quest.runway.page.PageAuthoringValidator;
import mx.quest.runway.web.SiteTemplateResolver;
import org.attoparser.ParseException;
import org.springframework.expression.ExpressionException;
import org.thymeleaf.exceptions.TemplateEngineException;
import org.thymeleaf.exceptions.TemplateProcessingException;

/**
 * Says why a page could not be rendered, to the person who wrote it: what the template engine found wrong, and where.
 *
 * <p>Only the engine's own words are used. An exception raised below it (a plugin's widget, a store, the disk) can
 * carry a value or a path of the server, so for those the engine's account of where it happened is all that is said.
 * And the engine names a template by the file it read, which tells an author nothing and shows a site where the
 * server keeps its data: files become template names, and a preview's scratch page becomes the page itself.
 */
public final class RenderFailure {

    private static final String UNKNOWN = "A part of the page that is not its own source failed, such as a widget. "
            + "The server log has the details.";

    /** The position the engine puts in a message, which names the template; it is said again without the name. */
    private static final Pattern POSITION = Pattern.compile(
            "\\s*\\((?:template: \"[^\"]*\"[^)]*|line \\d+[^)]*|Line = \\d+[^)]*)\\)");
    private static final Pattern SCRATCH = Pattern.compile(
            Pattern.quote(PageAuthoringValidator.SCRATCH_SLUG_PREFIX) + "[0-9a-f]+");

    private RenderFailure() {
    }

    /**
     * The reason of {@code failure}, for the author of the page.
     *
     * @param siteId the site whose page it is
     * @param slug   the page's id
     */
    public static String reason(Throwable failure, String siteId, String slug) {
        String message = null;
        Integer line = null;
        Integer column = null;
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (engine(t) && t.getMessage() != null && !quotesAnother(t)) {
                message = t.getMessage(); // the deepest is the most exact
            }
            if (t instanceof TemplateProcessingException at && at.getLine() != null) {
                line = at.getLine();
                column = at.getCol();
            } else if (t instanceof ParseException at && at.getLine() != null) {
                line = at.getLine();
                column = at.getCol();
            }
        }
        String said = message == null ? UNKNOWN : POSITION.matcher(message).replaceAll("");
        said = Pattern.compile("(?:[A-Za-z]:)?[/\\\\][^\"'\\[\\]\\r\\n]*[/\\\\]sites[/\\\\]" + Pattern.quote(siteId)
                + "[/\\\\]templates[/\\\\]").matcher(said).replaceAll("");
        said = said.replace(SiteTemplateResolver.PREFIX + siteId + "/", "");
        said = SCRATCH.matcher(said).replaceAll(Matcher.quoteReplacement(slug)).strip();
        return line == null ? said : said + " (line " + line + (column == null ? "" : ", column " + column) + ")";
    }

    private static boolean engine(Throwable t) {
        return t instanceof TemplateEngineException || t instanceof ParseException || t instanceof ExpressionException;
    }

    /** Whether an exception of the engine only repeats what one that is not the engine's said. */
    private static boolean quotesAnother(Throwable t) {
        for (Throwable below = t.getCause(); below != null; below = below.getCause()) {
            if (!engine(below) && below.getMessage() != null && t.getMessage().contains(below.getMessage())) {
                return true;
            }
        }
        return false;
    }
}
