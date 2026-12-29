package mx.quest.runway.quality;

import static org.assertj.core.api.Assertions.assertThat;

import org.attoparser.ParseException;
import org.junit.jupiter.api.Test;
import org.thymeleaf.exceptions.TemplateInputException;
import org.thymeleaf.exceptions.TemplateProcessingException;

/** The reason an author reads: the engine's words and the position, never a path, a scratch name or a widget's text. */
class RenderFailureTest {

    private static final String FILE = "/opt/run way/data/sites/acme/templates/rw-preview-0123abcdef.html";

    private static String reason(Throwable failure) {
        return RenderFailure.reason(failure, "acme", "home");
    }

    @Test
    void theFileIsNotNamedAndThePositionIs() {
        assertThat(reason(new TemplateInputException("An error happened during template parsing", FILE, 3, 14,
                new ParseException("Malformed markup: Attribute \"a\" appears more than once", 3, 14))))
                .isEqualTo("Malformed markup: Attribute \"a\" appears more than once (line 3, column 14)");
        assertThat(reason(new TemplateInputException("An error happened during template parsing", FILE,
                (Throwable) null))).isEqualTo("An error happened during template parsing");
    }

    @Test
    void templatesAreNamedAsTheSiteNamesThem() {
        assertThat(reason(new TemplateInputException("Error resolving template [__site__/acme/_none]")))
                .isEqualTo("Error resolving template [_none]");
        assertThat(reason(new TemplateInputException("cannot read " + FILE))).isEqualTo("cannot read home.html");
        assertThat(reason(new TemplateInputException("no [__site__/acme/rw-preview-0123abcdef]")))
                .isEqualTo("no [home]");
    }

    @Test
    void whatFailedBelowTheEngineIsNotQuoted() {
        RuntimeException widget = new IllegalStateException("jdbc://db.internal password=x");
        assertThat(reason(widget)).doesNotContain("jdbc").contains("server log");
        assertThat(reason(new TemplateInputException("An error happened during template parsing", FILE,
                new ParseException(widget)))).isEqualTo("An error happened during template parsing");
        assertThat(reason(new TemplateProcessingException("Exception evaluating: " + widget.getMessage(), widget)))
                .doesNotContain("jdbc");
    }
}
