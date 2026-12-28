package mx.quest.runway.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

/**
 * The style sheets of the pages the kernel writes itself, without a template or a static file, so that they work when
 * those are the problem: maintenance, the console's error page, an expired session. A site may answer with one of them
 * under its own {@linkplain RunwayCspProperties#forStrictSite() strict policy}, which allows no inline style; it names
 * these by their {@linkplain #hashes() hash} instead.
 *
 * <p>Each constant is exactly what stands between {@code <style>} and {@code </style>}: the browser hashes that text,
 * so a page must write the constant and nothing else there.
 */
public final class KernelPageStyles {

    /** {@code MaintenanceSiteFilter}'s page. */
    public static final String MAINTENANCE = """

              body{font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:#f6f8fb;color:#334;
                   display:flex;min-height:100vh;margin:0;align-items:center;justify-content:center}
              .card{max-width:32rem;padding:2.5rem;text-align:center}
              h1{font-size:1.5rem;margin:0 0 .75rem}
              p{line-height:1.6;color:#5a6a7a;margin:0}
              .icon{font-size:3rem;margin-bottom:1rem}
            """;

    private static final String CARD = "*{box-sizing:border-box}html,body{height:100%;margin:0}"
            + "body{display:flex;align-items:center;justify-content:center;min-height:100%;padding:1.5rem;"
            + "font-family:system-ui,-apple-system,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;"
            + "background:#f6f8fb;color:#1d273b}"
            + ".card{max-width:32rem;width:100%;background:#fff;border:1px solid #e6e9f0;border-radius:.75rem;"
            + "box-shadow:0 1px 3px rgba(29,39,59,.08);padding:2.5rem;text-align:center}";

    /** {@code RunwayErrorController}'s page for the console and the reserved paths. */
    public static final String CONSOLE_ERROR = CARD
            + ".code{font-size:3.5rem;font-weight:700;line-height:1;color:#4263eb;letter-spacing:-.02em}"
            + ".reason{margin:.5rem 0 0;font-size:1.25rem;font-weight:600}"
            + ".msg{margin:.75rem 0 1.5rem;color:#667082}"
            + ".back{display:inline-block;padding:.5rem 1rem;border-radius:.5rem;background:#4263eb;color:#fff;"
            + "text-decoration:none;font-weight:600}.back:hover{background:#364fc7}";

    /** {@code CsrfExpiryAccessDeniedHandler}'s page. */
    public static final String SESSION_EXPIRED = CARD
            + ".icon{font-size:2.5rem;line-height:1}"
            + ".title{margin:.5rem 0 0;font-size:1.35rem;font-weight:700}"
            + ".msg{margin:.75rem 0 1.5rem;color:#667082}"
            + ".signin{display:inline-block;padding:.5rem 1.1rem;border-radius:.5rem;background:#4263eb;"
            + "color:#fff;text-decoration:none;font-weight:600}.signin:hover{background:#364fc7}";

    private static final List<String> HASHES =
            Stream.of(MAINTENANCE, CONSOLE_ERROR, SESSION_EXPIRED).map(KernelPageStyles::source).toList();

    private KernelPageStyles() {
    }

    /** The CSP source ({@code 'sha256-…'}) of each style sheet above. */
    public static List<String> hashes() {
        return HASHES;
    }

    static String source(String style) {
        try {
            return "'sha256-" + Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(style.getBytes(StandardCharsets.UTF_8))) + "'";
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }
}
