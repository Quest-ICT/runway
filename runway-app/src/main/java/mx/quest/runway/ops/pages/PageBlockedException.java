package mx.quest.runway.ops.pages;

import java.util.List;
import java.util.Map;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.spi.model.Finding;

/**
 * The quality checks refused to publish a page, or to save a published one: nothing was changed. Carries the findings,
 * which the console shows in the operator's language and the admin API returns as {@code findings}.
 */
public class PageBlockedException extends OperationException {

    /** The stable code. */
    public static final String CODE = "page.quality-blocked";

    private final transient List<Finding> findings;

    public PageBlockedException(List<Finding> findings) {
        super(Kind.UNPROCESSABLE, CODE, "Nothing was changed: this site publishes only pages without quality errors, "
                + "and this one has some. Fix what `findings` lists and send it again.", null,
                Map.of("findings", findings.stream().map(PageResults.FindingOut::of).toList()));
        this.findings = List.copyOf(findings);
    }

    /** What blocked it; never empty. */
    public List<Finding> findings() {
        return findings;
    }
}
