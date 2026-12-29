package mx.quest.runway.web;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import org.springframework.core.MethodParameter;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.ResourceRegion;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.ResourceHttpMessageConverter;
import org.springframework.http.converter.ResourceRegionHttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

/**
 * Keeps the file out of two answers that must not carry one, for every controller that answers with a
 * {@link Resource}.
 *
 * <ul>
 *   <li><b>A range that is not in the file.</b> Spring sets {@code 416} and the file's length, and then writes the whole
 *       file under that status. A client that asked for the end of a large video got all of it.</li>
 *   <li><b>{@code HEAD}.</b> Spring writes the file and the server throws it away. Beyond wasting the read, the server
 *       commits the answer on the first large write, before Spring Security has added its headers
 *       ({@link BufferingResponseWrapper}), so the {@code HEAD} of a large file lacked them.</li>
 * </ul>
 */
@ControllerAdvice
public class NoBodyForHeadOrBadRange implements ResponseBodyAdvice<Object> {

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        return ResourceHttpMessageConverter.class.isAssignableFrom(converterType)
                || ResourceRegionHttpMessageConverter.class.isAssignableFrom(converterType);
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter returnType, MediaType contentType,
                                  Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request,
                                  ServerHttpResponse response) {
        if (response instanceof ServletServerHttpResponse servlet && servlet.getServletResponse().getStatus() == 416) {
            response.getHeaders().setContentLength(0);
            return null;
        }
        if (!HttpMethod.HEAD.equals(request.getMethod())) {
            return body;
        }
        HttpHeaders headers = response.getHeaders();
        try {
            if (body instanceof Resource resource) {
                describe(headers, contentType, resource.contentLength());
                return null;
            }
            if (body instanceof List<?> regions && regions.size() == 1
                    && regions.getFirst() instanceof ResourceRegion region) {
                long size = region.getResource().contentLength();
                long last = Math.min(region.getPosition() + region.getCount(), size) - 1;
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + region.getPosition() + "-" + last + "/" + size);
                describe(headers, contentType, last - region.getPosition() + 1);
                return null;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("the length of a file", e);
        }
        return body; // several ranges at once: rare, and the converter alone knows the parts' separators
    }

    private static void describe(HttpHeaders headers, MediaType contentType, long length) {
        if (headers.getContentType() == null && contentType != null) {
            headers.setContentType(contentType);
        }
        headers.setContentLength(length);
    }
}
