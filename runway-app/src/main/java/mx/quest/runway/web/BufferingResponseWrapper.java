package mx.quest.runway.web;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Buffers the response body so an egress filter can examine and rewrite it once, with a hard cap
 * that bounds memory: a filter must not hold an arbitrarily large download in RAM just because it
 * <em>might</em> want to rewrite an HTML page.
 *
 * <p><b>Capture vs. overflow.</b> While the buffered size stays at or below {@code maxBufferBytes},
 * every byte is captured and nothing reaches the client; {@link #capturedBytes()} then returns the
 * whole body for rewriting. The moment a write pushes the buffer past the cap the wrapper
 * <b>overflows</b>: the bytes buffered so far are flushed to the real output stream and every
 * subsequent write passes straight through. A caller <b>must</b> check {@link #isOverflowed()} and,
 * when {@code true}, leave the (already-streaming) response alone — {@link #capturedBytes()} is no
 * longer meaningful.
 *
 * <p><b>Only a body the filter can use is captured whole.</b> A subclass or caller says which responses it would
 * rewrite ({@link #wanted}). Any other body, and one whose declared length is over the cap, is held only until
 * {@link #HOLD_BYTES} have been written and then streams: a large download costs next to no memory, however slowly its
 * client reads it. (Up to 1.5.1 every body was captured up to the cap, and the array stayed allocated until the client had
 * read the last byte: 24 MB or more for each download in progress.) A body released like this counts as
 * {@linkplain #isOverflowed() overflowed}: it is on its way and the filter leaves it alone. A smaller one is captured
 * whole, as always.
 *
 * <p><b>Why anything is held at all.</b> Spring Security adds its headers ({@code X-Content-Type-Options},
 * {@code X-Frame-Options}, {@code Strict-Transport-Security}, {@code Cache-Control: no-store}…) only when the response is
 * about to commit, which it takes to be when {@code getBufferSize()} bytes have been written. The container commits
 * sooner, on one large write. Released from its first byte, a file would go out without them.
 *
 * <p><b>Content-Length is withheld while capturing.</b> A rewriting filter changes the body length, so a downstream
 * {@code Content-Length} (via {@code setContentLength*} or a header) does not reach the real response; the filter sets
 * the final length itself after rewriting. A body that is released is not rewritten, so its declared length goes with
 * it. Every other header, status, and content-type operation passes through unchanged,
 * so the real response still carries the correct metadata even on overflow.
 *
 * <p><b>Callers MUST bypass {@code HEAD}.</b> Because Content-Length is withheld and a rewriting filter
 * re-stamps it from {@link #capturedBytes()}, wrapping a <em>body-less</em> response (a {@code HEAD}, where a
 * handler like Spring's {@code ResourceHttpRequestHandler} writes no body) makes the filter re-stamp
 * {@code Content-Length: 0}, clobbering the handler's correct length. There is nothing to rewrite on a HEAD
 * anyway, so every filter that constructs this wrapper (currently {@link CompressionFilter} and
 * {@link mx.quest.runway.head.HeadInjectionFilter}) short-circuits {@code HEAD} before wrapping.
 *
 * <p><b>An error sent downstream ends the filter's say over the body.</b> {@code sendError} passes straight through
 * (the status and the container's error handling must happen) and discards anything captured so far, as the servlet
 * contract does for the real buffer. From then on the container owns the response — it renders the error page in its
 * own dispatch — so a filter must check {@link #isErrorSent()} and write nothing: writing the (empty) captured body
 * into a response the container has closed is what made every {@code /__assets} 404 log a Jetty
 * {@code EofException} stack trace.
 *
 * <p>Not thread-safe: one instance wraps one response for one request, as servlet wrappers do.
 */
public class BufferingResponseWrapper extends HttpServletResponseWrapper {

    /** The least that is held of any body before it may stream; always at least twice the container's buffer. */
    static final int HOLD_BYTES = 64 * 1024;

    private final long maxBufferBytes;
    /** The captured bytes; replaced by an empty one once they are handed on, so the memory is freed. */
    private ByteArrayOutputStream buffer = new ByteArrayOutputStream(0);
    /** The length the handler declared, or {@code -1}. */
    private long declaredLength = -1;
    /** Whether this body is known to be one the filter wants, whole. */
    private boolean keeping;
    /** Whether bytes written now belong to a body already given up. */
    private boolean discarding;

    private ServletOutputStream outputStream;
    private PrintWriter writer;
    private boolean overflowed;
    private boolean errorSent;
    /** Overflow hook (see the 3-arg constructor), or {@code null}. */
    private final Runnable onOverflow;

    /**
     * @param response       the real response to wrap (never {@code null})
     * @param maxBufferBytes the cap, in bytes, beyond which the wrapper overflows to the real stream
     */
    public BufferingResponseWrapper(HttpServletResponse response, long maxBufferBytes) {
        this(response, maxBufferBytes, null);
    }

    /**
     * @param onOverflow run once, at the moment the cap is exceeded and <b>before</b> the first byte reaches the
     *                   real response (still uncommitted) — the caller's chance to adjust headers for a body it will
     *                   no longer be able to rewrite; {@code null} for none
     */
    public BufferingResponseWrapper(HttpServletResponse response, long maxBufferBytes, Runnable onOverflow) {
        super(response);
        this.maxBufferBytes = maxBufferBytes;
        this.onOverflow = onOverflow;
    }

    /**
     * Whether the filter would rewrite this body, judged by the response's headers. Asked only once more than
     * {@link #HOLD_BYTES} are being written; {@code false} lets the body stream from then on. By default every body is
     * wanted.
     */
    protected boolean wanted() {
        return true;
    }

    /** Called before the first byte of a body that is not {@link #wanted} leaves, while headers can still change. */
    protected void beforePassThrough() {
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
        if (writer != null) {
            throw new IllegalStateException("getWriter() has already been called on this response");
        }
        if (outputStream == null) {
            outputStream = new CapturingStream();
        }
        return outputStream;
    }

    @Override
    public PrintWriter getWriter() throws IOException {
        if (writer == null) {
            if (outputStream != null) {
                throw new IllegalStateException("getOutputStream() has already been called on this response");
            }
            writer = new PrintWriter(new OutputStreamWriter(getOutputStream(), charset()));
        }
        return writer;
    }

    @Override
    public void flushBuffer() throws IOException {
        if (writer != null) {
            writer.flush(); // push pending characters into the byte buffer (or the real stream, if overflowed)
        }
        if (overflowed) {
            getResponse().flushBuffer();
        }
        // While still capturing, deliberately do NOT commit the real response.
    }

    @Override
    public void sendError(int sc) throws IOException {
        errorSent();
        super.sendError(sc);
    }

    @Override
    public void sendError(int sc, String msg) throws IOException {
        errorSent();
        super.sendError(sc, msg);
    }

    private void errorSent() {
        errorSent = true;
        if (writer != null) {
            writer.flush(); // drain pending characters so the reset below leaves nothing behind
        }
        if (!overflowed) {
            buffer.reset(); // sendError discards the unsent body; so does this buffer
        }
    }

    /**
     * Whether the downstream handler called {@code sendError}. If {@code true}, the container owns the response and
     * renders its error page; the caller must not write a body (or set headers that describe one).
     */
    public boolean isErrorSent() {
        return errorSent;
    }

    /** Whether the cap was exceeded; if {@code true} the body has already streamed and must be left alone. */
    public boolean isOverflowed() {
        return overflowed;
    }

    /**
     * The fully captured body. Meaningful only when {@link #isOverflowed()} is {@code false}. Flushes
     * a pending writer first, so any buffered characters are encoded into the returned bytes.
     *
     * @return the captured bytes (a fresh array; empty when nothing was written)
     */
    public byte[] capturedBytes() {
        if (writer != null) {
            writer.flush();
        }
        return buffer.toByteArray();
    }

    /** {@link #capturedBytes()}, giving up the wrapper's own copy: for a caller about to write to a slow client. */
    public byte[] takeCapturedBytes() {
        byte[] body = capturedBytes();
        buffer = new ByteArrayOutputStream(0);
        return body;
    }

    /** Clears the response as the container does, and with it what was captured and the declared length. */
    @Override
    public void reset() {
        super.reset(); // throws once committed, and then nothing below may change
        startOver();
        writer = null; // as the servlet contract has it: the next body may use the other kind
        outputStream = null;
    }

    /** As {@link #reset()}; the headers stay, except the length of a body that is not coming any more. */
    @Override
    public void resetBuffer() {
        super.resetBuffer();
        if (overflowed) {
            super.setHeader("Content-Length", null);
        }
        startOver();
    }

    private void startOver() {
        if (writer != null) {
            discarding = true; // what it still holds would lead the next body
            writer.flush();
            discarding = false;
        }
        buffer = new ByteArrayOutputStream(0);
        declaredLength = -1;
        keeping = false;
        overflowed = false;
    }

    private Charset charset() {
        String name = getCharacterEncoding();
        if (name == null || name.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(name);
        } catch (RuntimeException ex) {
            return StandardCharsets.UTF_8;
        }
    }

    // --- Content-Length is withheld (remembered, for a body that passes through); the filter sets the final one. ---

    @Override
    public void setContentLength(int len) {
        declaredLength = len;
    }

    @Override
    public void setContentLengthLong(long len) {
        declaredLength = len;
    }

    private void declareLength(String value) {
        try {
            declaredLength = value == null ? -1 : Long.parseLong(value.trim());
        } catch (NumberFormatException notALength) {
            declaredLength = -1;
        }
    }

    @Override
    public void setHeader(String name, String value) {
        if (isContentLength(name)) {
            declareLength(value);
        } else {
            super.setHeader(name, value);
        }
    }

    @Override
    public void addHeader(String name, String value) {
        if (isContentLength(name)) {
            declareLength(value);
        } else {
            super.addHeader(name, value);
        }
    }

    @Override
    public void setIntHeader(String name, int value) {
        if (isContentLength(name)) {
            declaredLength = value;
        } else {
            super.setIntHeader(name, value);
        }
    }

    @Override
    public void addIntHeader(String name, int value) {
        if (isContentLength(name)) {
            declaredLength = value;
        } else {
            super.addIntHeader(name, value);
        }
    }

    private static boolean isContentLength(String name) {
        return "Content-Length".equalsIgnoreCase(name);
    }

    /** Captures written bytes until the cap is exceeded, then overflows to the real output stream. */
    private final class CapturingStream extends ServletOutputStream {

        private ServletOutputStream real;

        /** Before {@code more} bytes are written: lets the body go if it is large and not to be captured whole. */
        private void decide(int more) throws IOException {
            if (overflowed || keeping || buffer.size() + (long) more <= holdBytes()) {
                return;
            }
            if (!wanted()) {
                overflowed = true;
                beforePassThrough();
                release();
            } else if (declaredLength > maxBufferBytes) {
                overflow();
            } else {
                keeping = true;
            }
        }

        private long holdBytes() {
            return Math.max(HOLD_BYTES, 2L * getBufferSize());
        }

        @Override
        public void write(int b) throws IOException {
            if (discarding) {
                return;
            }
            decide(1);
            if (overflowed) {
                real.write(b);
                return;
            }
            buffer.write(b);
            if (buffer.size() > maxBufferBytes) {
                overflow();
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (discarding) {
                return;
            }
            decide(len);
            if (overflowed) {
                real.write(b, off, len);
                return;
            }
            buffer.write(b, off, len);
            if (buffer.size() > maxBufferBytes) {
                overflow();
            }
        }

        private void overflow() throws IOException {
            overflowed = true;
            if (onOverflow != null) {
                onOverflow.run();
            }
            release();
        }

        /** Hands what was captured to the real stream and gives the memory up. */
        private void release() throws IOException {
            // The body goes out as the handler wrote it, so its length stands (unless it has already proved too short).
            if (declaredLength >= buffer.size() && !getResponse().isCommitted()) {
                getResponse().setContentLengthLong(declaredLength);
            }
            real = getResponse().getOutputStream();
            ByteArrayOutputStream captured = buffer;
            buffer = new ByteArrayOutputStream(0);
            captured.writeTo(real);
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            // blocking I/O only — async writes are not used on the render path
        }
    }
}
