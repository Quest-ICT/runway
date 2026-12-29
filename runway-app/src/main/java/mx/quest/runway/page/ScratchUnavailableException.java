package mx.quest.runway.page;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * The files a page has to be rendered from could not be written to the site's folder: the disk is full, or read-only.
 * It is the server's fault and says nothing about the page, so it must never be reported as an error in the page's
 * source: nobody can fix it there, and an approver would send back work that is fine.
 */
public class ScratchUnavailableException extends UncheckedIOException {

    private static final long serialVersionUID = 1L;

    public ScratchUnavailableException(String message, IOException cause) {
        super(message, cause);
    }
}
