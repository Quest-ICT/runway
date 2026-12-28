package mx.quest.runway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.servlet.ServletException;
import java.io.IOException;
import org.eclipse.jetty.http.HttpException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/** What the access log and the metrics record when the chain ends with an exception. */
class FinalStatusTest {

    @Test
    void aNormalReturnKeepsTheResponsesStatus() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setStatus(404);
        assertEquals(404, FinalStatus.of(response, null));
    }

    @Test
    void anExceptionIsAServerErrorUnlessTheServerGaveItACode() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertEquals(500, FinalStatus.of(response, new ServletException(new IllegalStateException("x"))));
        assertEquals(408, FinalStatus.of(response,
                new ServletException(new IOException(new HttpException.RuntimeException(408, "too slow")))));
        assertEquals(408, FinalStatus.of(response, new HttpException.RuntimeException(400, "bad form",
                new HttpException.RuntimeException(408, "too slow"))), "the form reader's 400 hides it");
        assertEquals(413, FinalStatus.of(response, new HttpException.RuntimeException(413, "too large")));
    }

    @Test
    void aResponseAlreadyOnItsWayKeepsTheStatusItWasSentWith() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setCommitted(true);
        assertEquals(200, FinalStatus.of(response, new IllegalStateException("half way")));
    }
}
