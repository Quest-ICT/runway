package mx.quest.runway.web;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/** Capture, overflow, and the Content-Length-withholding contract of the buffering wrapper. */
class BufferingResponseWrapperTest {

    @Test
    void capturesOutputStreamWritesWithoutTouchingTheRealResponse() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = new BufferingResponseWrapper(real, 1024);

        byte[] payload = "hello world".getBytes(StandardCharsets.UTF_8);
        wrapper.getOutputStream().write(payload);
        wrapper.flushBuffer();

        assertFalse(wrapper.isOverflowed());
        assertArrayEquals(payload, wrapper.capturedBytes());
        assertEquals(0, real.getContentAsByteArray().length, "nothing should reach the real response while capturing");
    }

    @Test
    void capturesWriterWritesUsingTheResponseCharset() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = new BufferingResponseWrapper(real, 1024);
        wrapper.setContentType("text/html;charset=UTF-8");

        wrapper.getWriter().write("héllo"); // héllo
        wrapper.flushBuffer();

        assertFalse(wrapper.isOverflowed());
        assertArrayEquals("héllo".getBytes(StandardCharsets.UTF_8), wrapper.capturedBytes());
    }

    @Test
    void overflowStreamsThroughAndFlagsOverflow() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = new BufferingResponseWrapper(real, 4); // tiny cap

        byte[] payload = "0123456789".getBytes(StandardCharsets.UTF_8);
        wrapper.getOutputStream().write(payload);
        wrapper.flushBuffer();

        assertTrue(wrapper.isOverflowed());
        assertArrayEquals(payload, real.getContentAsByteArray(), "all bytes should have streamed to the real response");
    }

    @Test
    void contentLengthIsWithheldButOtherHeadersPassThrough() {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = new BufferingResponseWrapper(real, 1024);

        wrapper.setContentLength(999);
        wrapper.setHeader("Content-Length", "999");
        wrapper.setIntHeader("Content-Length", 999);
        wrapper.setHeader("X-Test", "kept");

        assertNotEquals(999, real.getContentLength(), "setContentLength must not propagate");
        assertNull(real.getHeader("Content-Length"), "a Content-Length header must not propagate");
        assertEquals("kept", real.getHeader("X-Test"), "unrelated headers must pass through");
    }

    @Test
    void sendErrorPassesThroughDiscardsTheCaptureAndIsReported() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = new BufferingResponseWrapper(real, 1024);
        wrapper.getWriter().write("half a page");
        assertFalse(wrapper.isErrorSent());

        wrapper.sendError(404, "gone");

        assertTrue(wrapper.isErrorSent(), "the caller learns the container owns the response");
        assertEquals(404, real.getStatus(), "the status reaches the real response");
        assertEquals("gone", real.getErrorMessage());
        assertEquals(0, wrapper.capturedBytes().length, "the unsent body is discarded, as sendError does");
    }

    @Test
    void sendErrorWithoutAMessageIsReportedToo() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = new BufferingResponseWrapper(real, 1024);

        wrapper.sendError(500);

        assertTrue(wrapper.isErrorSent());
        assertEquals(500, real.getStatus());
    }

    /** A wrapper that wants only {@code text/html}, like the filters that use it. */
    private static BufferingResponseWrapper htmlOnly(MockHttpServletResponse real, long cap) {
        return new BufferingResponseWrapper(real, cap) {
            @Override
            protected boolean wanted() {
                return getContentType() != null && getContentType().startsWith("text/html");
            }
        };
    }

    private static final int HOLD = BufferingResponseWrapper.HOLD_BYTES;

    private static byte[] bytes(int length) {
        byte[] body = new byte[length];
        new java.util.Random(length).nextBytes(body);
        return body;
    }

    @Test
    void aLargeUnwantedBodyStreamsWithItsLengthOnceALittleIsHeld() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = htmlOnly(real, 1024 * 1024);
        wrapper.setContentType("image/png");
        wrapper.setHeader("Content-Length", String.valueOf(HOLD + 10));
        byte[] body = bytes(HOLD + 10);

        wrapper.getOutputStream().write(body, 0, HOLD);
        assertEquals(0, real.getContentAsByteArray().length, "held: whoever adds headers at commit has not done so yet");
        assertNull(real.getHeader("Content-Length"));

        wrapper.getOutputStream().write(body, HOLD, 5);
        assertEquals(HOLD + 5, real.getContentAsByteArray().length, "released, and nothing more is held");
        assertEquals(String.valueOf(HOLD + 10), real.getHeader("Content-Length"));
        for (int i = HOLD + 5; i < body.length; i++) {
            wrapper.getOutputStream().write(body[i]);
        }
        assertArrayEquals(body, real.getContentAsByteArray());
        assertTrue(wrapper.isOverflowed(), "the caller leaves it alone");
        assertEquals(0, wrapper.capturedBytes().length);
    }

    @Test
    void aSmallUnwantedBodyIsCapturedWholeAsAlways() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = htmlOnly(real, 1024 * 1024);
        wrapper.setContentType("application/json");
        wrapper.getOutputStream().write(new byte[] {1, 2});
        wrapper.flushBuffer();

        assertFalse(wrapper.isOverflowed());
        assertArrayEquals(new byte[] {1, 2}, wrapper.capturedBytes());
    }

    @Test
    void aWantedBodyDeclaredLargerThanTheCapIsNotCapturedToTheCap() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = htmlOnly(real, 1024 * 1024);
        wrapper.setContentType("text/html");
        wrapper.setContentLengthLong(2 * 1024 * 1024);

        wrapper.getOutputStream().write(bytes(HOLD + 1));

        assertEquals(HOLD + 1, real.getContentAsByteArray().length);
        assertEquals(String.valueOf(2 * 1024 * 1024), real.getHeader("Content-Length"));
    }

    @Test
    void aWantedBodyIsKeptToTheCap() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = htmlOnly(real, 4 * HOLD);
        wrapper.setContentType("text/html");
        wrapper.getOutputStream().write(bytes(4 * HOLD));
        assertFalse(wrapper.isOverflowed());

        wrapper.getOutputStream().write(1);
        assertTrue(wrapper.isOverflowed());
        assertEquals(4 * HOLD + 1, real.getContentAsByteArray().length);
    }

    @Test
    void aDeclaredLengthTheBodyHasAlreadyPassedIsNotReleased() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper wrapper = htmlOnly(real, 4);
        wrapper.setContentType("text/html");
        wrapper.setContentLength(3);

        wrapper.getOutputStream().write(new byte[] {1, 2, 3, 4, 5, 6});

        assertEquals(6, real.getContentAsByteArray().length);
        assertNull(real.getHeader("Content-Length"));
    }

    @Test
    void theContentTypeMayComeAfterTheFirstBytes() throws Exception {
        MockHttpServletResponse real = new MockHttpServletResponse();
        BufferingResponseWrapper page = htmlOnly(real, 4 * HOLD);
        page.getOutputStream().write(1);
        page.setContentType("text/html");
        page.getOutputStream().write(bytes(HOLD));
        assertFalse(page.isOverflowed());
        assertEquals(HOLD + 1, page.capturedBytes().length);
    }

    @Test
    void takingTheCapturedBytesGivesUpTheCopy() throws Exception {
        BufferingResponseWrapper wrapper = new BufferingResponseWrapper(new MockHttpServletResponse(), 1024);
        wrapper.getOutputStream().write(new byte[] {1, 2});

        assertArrayEquals(new byte[] {1, 2}, wrapper.takeCapturedBytes());
        assertEquals(0, wrapper.capturedBytes().length);
    }

    @Test
    void anotherBodyAfterAResetStartsAfresh() throws Exception {
        for (boolean whole : new boolean[] {true, false}) {
            List<String> removed = new ArrayList<>();
            MockHttpServletResponse real = new MockHttpServletResponse() {
                @Override
                public void setHeader(String name, String value) {
                    if (value == null) {
                        removed.add(name); // a container removes the header; the mock ignores the call
                    } else {
                        super.setHeader(name, value);
                    }
                }
            };
            real.setBufferSize(10 * HOLD); // so that what was released is not committed yet
            BufferingResponseWrapper wrapper = htmlOnly(real, 1024 * 1024);
            wrapper.setContentType("application/octet-stream");
            wrapper.setContentLength(100 * HOLD);
            wrapper.getOutputStream().write(bytes(30 * HOLD), 0, 21 * HOLD);
            real.setCommitted(false);
            assertTrue(wrapper.isOverflowed());

            if (whole) {
                wrapper.reset();
            } else {
                wrapper.resetBuffer();
            }
            wrapper.setContentType("text/html");
            wrapper.getOutputStream().write(new byte[] {9});

            assertFalse(wrapper.isOverflowed(), "the error page is captured, to be completed like any page");
            assertArrayEquals(new byte[] {9}, wrapper.capturedBytes());
            assertTrue(whole ? real.getHeader("Content-Length") == null : removed.contains("Content-Length"),
                    "not the length of the file that is not coming");
            assertEquals(0, real.getContentAsByteArray().length);
        }
    }

    @Test
    void whatTheWriterStillHeldDoesNotLeadTheNextBody() throws Exception {
        for (boolean whole : new boolean[] {true, false}) {
            for (long cap : new long[] {0, 1024 * 1024}) {
                MockHttpServletResponse real = new MockHttpServletResponse();
                BufferingResponseWrapper wrapper = new BufferingResponseWrapper(real, cap);
                wrapper.getWriter().write("half a page"); // still in the writer
                if (whole) {
                    wrapper.reset();
                    wrapper.getOutputStream().write('x'); // allowed again after a reset
                } else {
                    wrapper.resetBuffer();
                    wrapper.getWriter().write('x');
                }
                wrapper.flushBuffer();
                assertEquals("x", real.getContentAsString() + new String(wrapper.capturedBytes(),
                        StandardCharsets.UTF_8), whole + " " + cap);
            }
        }
    }
}
