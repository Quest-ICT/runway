package mx.quest.runway.api;

import jakarta.servlet.http.HttpServletRequest;
import mx.quest.runway.endpoint.BoundedBodyRequest;
import mx.quest.runway.ops.OperationException;
import mx.quest.runway.web.RequestPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.util.WebUtils;
import tools.jackson.databind.exc.UnrecognizedPropertyException;

/**
 * Turns every exception an admin API handler lets out into a {@linkplain ApiProblem problem document}. Scoped to
 * the API's package and to controllers marked {@link AdminApi}, so the console's HTML error handling is untouched.
 *
 * <p>An {@link ApiException} carries its own status, code and detail. Spring's request-binding failures become
 * {@code 400}/{@code 405}/{@code 406}/{@code 415} with codes of their own. Anything else is a fault of the server:
 * {@code 500 internal.error}, with a fixed sentence for the client (an exception message can carry a path, a value
 * or plugin text, so it is never sent) and the full exception in the server log.
 */
@RestControllerAdvice(basePackages = "mx.quest.runway.api", annotations = AdminApi.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiExceptionAdvice {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionAdvice.class);

    private static final MediaType PROBLEM = MediaType.parseMediaType(ApiProblem.MEDIA_TYPE);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiProblem> api(ApiException e, HttpServletRequest request) {
        ResponseEntity<ApiProblem> answer = respond(e.toProblem(RequestPaths.normalized(request)));
        if (e.retryAfterSeconds() <= 0) {
            return answer;
        }
        return ResponseEntity.status(answer.getStatusCode()).headers(answer.getHeaders())
                .header("Retry-After", Long.toString(e.retryAfterSeconds())).body(answer.getBody());
    }

    /** An operation's refusal: its kind decides the status, its code and message become the problem's. */
    @ExceptionHandler(OperationException.class)
    public ResponseEntity<ApiProblem> operation(OperationException e, HttpServletRequest request) {
        return respond(ApiException.from(e).toProblem(RequestPaths.normalized(request)));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiProblem> unreadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        // A chunked body cut off at runway.api.max-json-bytes surfaces here, through the JSON reader.
        BoundedBodyRequest bounded = WebUtils.getNativeRequest(request, BoundedBodyRequest.class);
        if (bounded != null && bounded.exceeded()) {
            return respond(ApiBodyLimitFilter.tooLarge(RequestPaths.normalized(request), bounded.cap()));
        }
        if (e.getCause() instanceof UnrecognizedPropertyException unknown) { // only for a StrictBody
            String name = unknown.getPropertyName();
            return respond(field(HttpStatus.BAD_REQUEST, "request.unknown-field", JsonPatch.unknownField(name,
                    unknown.getKnownPropertyIds()), name, request));
        }
        return respond(ApiProblem.of(HttpStatus.BAD_REQUEST, "request.malformed-body",
                "The request body is not valid JSON for this operation. Send a JSON object as the operation's "
                        + "description shows.", RequestPaths.normalized(request)));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiProblem> missingParameter(MissingServletRequestParameterException e,
                                                       HttpServletRequest request) {
        return respond(field(HttpStatus.BAD_REQUEST, "request.missing-parameter",
                "The query parameter '" + e.getParameterName() + "' is required.", e.getParameterName(), request));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiProblem> missingHeader(MissingRequestHeaderException e, HttpServletRequest request) {
        return respond(field(HttpStatus.BAD_REQUEST, "request.missing-header",
                "The header '" + e.getHeaderName() + "' is required.", e.getHeaderName(), request));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiProblem> typeMismatch(MethodArgumentTypeMismatchException e, HttpServletRequest request) {
        return respond(field(HttpStatus.BAD_REQUEST, "request.invalid-parameter",
                "The parameter '" + e.getName() + "' has a value of the wrong type.", e.getName(), request));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiProblem> method(HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        return respond(ApiProblem.of(HttpStatus.METHOD_NOT_ALLOWED, "request.method-not-allowed",
                "This path does not take " + e.getMethod() + ". The description lists the methods it takes.",
                RequestPaths.normalized(request)));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiProblem> mediaType(HttpServletRequest request) {
        return respond(ApiProblem.of(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "request.unsupported-media-type",
                "Send the body as application/json (uploads take application/octet-stream).",
                RequestPaths.normalized(request)));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ApiProblem> notAcceptable(HttpServletRequest request) {
        return respond(ApiProblem.of(HttpStatus.NOT_ACCEPTABLE, "request.not-acceptable",
                "This operation answers with application/json; accept it.", RequestPaths.normalized(request)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiProblem> unexpected(Exception e, HttpServletRequest request) {
        String path = RequestPaths.normalized(request);
        log.error("admin API {} {} failed", request.getMethod(), path, e);
        return respond(ApiProblem.of(HttpStatus.INTERNAL_SERVER_ERROR, "internal.error",
                "The server failed to complete the request. The server log has the details; retrying is safe with "
                        + "the Idempotency-Key the request carried, if it carried one.", path));
    }

    private static ApiProblem field(HttpStatus status, String code, String detail, String field,
                                    HttpServletRequest request) {
        return new ApiException(status, code, detail, field, java.util.Map.of())
                .toProblem(RequestPaths.normalized(request));
    }

    private static ResponseEntity<ApiProblem> respond(ApiProblem problem) {
        return ResponseEntity.status(problem.status())
                .header("Cache-Control", "no-store")
                .contentType(PROBLEM)
                .body(problem);
    }
}
