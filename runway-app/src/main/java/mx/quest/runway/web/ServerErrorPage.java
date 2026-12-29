package mx.quest.runway.web;

import java.nio.charset.StandardCharsets;
import mx.quest.runway.api.ApiListener;
import mx.quest.runway.api.ApiPaths;
import mx.quest.runway.api.ApiProblem;
import mx.quest.runway.api.ApiProblems;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.handler.ErrorHandler;
import org.eclipse.jetty.util.Callback;
import org.springframework.boot.jetty.ConfigurableJettyWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The page for a request the web server itself refuses, before any filter or site is involved: a malformed address such
 * as {@code /a%2Fb}, a header too large, a bad request line. The server's stock page names the product and repeats the
 * address, and has no security headers because no filter ran. This one says the status and nothing else, and its policy
 * lets it load and run nothing.
 *
 * <p>An admin API request refused this way gets the API's problem document instead, on either listener: a program that
 * reads {@code code} must not be handed a page.
 */
@Configuration(proxyBeanMethods = false)
public class ServerErrorPage {

    @Bean
    public WebServerFactoryCustomizer<ConfigurableJettyWebServerFactory> serverErrorPageCustomizer() {
        return factory -> factory.addServerCustomizers(server -> server.setErrorHandler(new Plain()));
    }

    /** Writes the status and its standard name. */
    static final class Plain extends ErrorHandler {

        @Override
        public boolean handle(Request request, Response response, Callback callback) {
            int status = response.getStatus();
            response.getHeaders().put(HttpHeader.CACHE_CONTROL, "no-store");
            response.getHeaders().put("X-Content-Type-Options", "nosniff");
            if (isApi(request)) {
                org.springframework.http.HttpStatus known = org.springframework.http.HttpStatus.resolve(status);
                send(response, callback, ApiProblem.MEDIA_TYPE, ApiProblems.toBytes(ApiProblems.ofStatus(
                        known == null ? org.springframework.http.HttpStatus.BAD_REQUEST : known, null)));
                return true;
            }
            String title = status + " " + HttpStatus.getMessage(status);
            byte[] page = ("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\"><title>" + title
                    + "</title></head><body><h1>" + title + "</h1></body></html>\n").getBytes(StandardCharsets.UTF_8);
            response.getHeaders().put("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
            send(response, callback, "text/html;charset=utf-8", page);
            return true;
        }

        private static void send(Response response, Callback callback, String type, byte[] body) {
            response.getHeaders().put(HttpHeader.CONTENT_TYPE, type);
            response.getHeaders().put(HttpHeader.CONTENT_LENGTH, body.length);
            response.write(true, java.nio.ByteBuffer.wrap(body), callback);
        }

        /** On the API's own listener, or for a path of the API as far as the refused address can be read. */
        private static boolean isApi(Request request) {
            if (ApiListener.CONNECTOR_NAME.equals(request.getConnectionMetaData().getConnector().getName())) {
                return true;
            }
            String path = request.getHttpURI() == null ? null : request.getHttpURI().getPath();
            return path != null && (ApiPaths.isApi(path) || ApiPaths.isApi(RequestPaths.decode(path)));
        }
    }
}
