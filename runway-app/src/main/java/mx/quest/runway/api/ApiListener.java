package mx.quest.runway.api;

import jakarta.servlet.ServletRequest;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The admin API's loopback listener: a second Jetty connector bound to a loopback address
 * ({@code runway.api.listen}, default {@code 127.0.0.1:8091}) that serves the API and nothing else.
 *
 * <p><b>"Local" means "arrived here".</b> A request that comes in on this connector is marked with
 * {@link #ATTRIBUTE} before the servlet pipeline sees it; the mark is set by the server, never from anything the
 * client sends, so a forwarded header or a proxy on the same host cannot produce it. A token with no source CIDRs is
 * accepted only on a marked request.
 *
 * <p><b>API only.</b> A request on this connector whose path is not under {@code /__api} is answered {@code 404}
 * right here, before the application: the listener never becomes a back door to the console or to a site. (Such a
 * refusal is not in the access log, which is part of the application.) The check uses Jetty's canonical decoded
 * path, and the API chain checks the mark again on the path Spring routes on.
 */
public final class ApiListener {

    /** The connector's name, by which the handler recognises its traffic. */
    public static final String CONNECTOR_NAME = "runway-api";

    /** The request attribute that marks a request as having arrived on this listener; its value is {@code TRUE}. */
    public static final String ATTRIBUTE = "runway.api.listener";

    private static final Logger log = LoggerFactory.getLogger(ApiListener.class);

    private final RunwayApiProperties.Listen address;
    private volatile ServerConnector connector;

    /** @param address the parsed {@code runway.api.listen}, or {@code null} when the listener is off */
    public ApiListener(RunwayApiProperties.Listen address) {
        this.address = address;
    }

    /** Whether {@code request} arrived on this listener. Always {@code false} when it is off. */
    public static boolean arrivedOn(ServletRequest request) {
        return Boolean.TRUE.equals(request.getAttribute(ATTRIBUTE));
    }

    /** Whether the listener is configured ({@code runway.api.listen} is not {@code off}). */
    public boolean enabled() {
        return address != null;
    }

    /** The port the listener is bound to, or {@code -1} before the server has started or when it is off. */
    public int boundPort() {
        ServerConnector current = connector;
        return current == null ? -1 : current.getLocalPort();
    }

    /**
     * Adds the connector and the marking handler to {@code server}. Called once, by the Jetty customizer, before the
     * server starts. The connector gets its own HTTP configuration: no server version header, and Jetty's own
     * request-rate check off, because the kernel's {@code RequestBodyRateHandler} wraps the whole server and covers
     * every connector.
     */
    void install(Server server) {
        if (address == null) {
            log.info("admin API loopback listener off (runway.api.listen=off)");
            return;
        }
        HttpConfiguration http = new HttpConfiguration();
        http.setSendServerVersion(false);
        http.setSendXPoweredBy(false);
        http.setMinRequestDataRate(0);
        // One acceptor and one selector: an administrative port takes few connections, and every thread it holds
        // comes out of the pool the sites share.
        ServerConnector added = new ServerConnector(server, 1, 1, new HttpConnectionFactory(http));
        added.setName(CONNECTOR_NAME);
        added.setHost(address.host());
        added.setPort(address.port());
        server.addConnector(added);
        server.setHandler(new MarkingHandler(server.getHandler()));
        this.connector = added;
        log.info("admin API loopback listener on {}:{} (runway.api.listen)", address.host(), address.port());
    }

    /** Marks requests from the API connector and refuses their non-API paths; other connectors pass untouched. */
    static final class MarkingHandler extends Handler.Wrapper {

        MarkingHandler(Handler handler) {
            super(handler);
        }

        @Override
        public boolean handle(Request request, Response response, Callback callback) throws Exception {
            if (!CONNECTOR_NAME.equals(request.getConnectionMetaData().getConnector().getName())) {
                return super.handle(request, response, callback);
            }
            String path = Request.getPathInContext(request);
            if (!ApiPaths.isApi(path)) {
                response.setStatus(404);
                response.getHeaders().put(HttpHeader.CONTENT_LENGTH, "0");
                response.getHeaders().put(HttpHeader.CACHE_CONTROL, "no-store");
                callback.succeeded();
                return true;
            }
            request.setAttribute(ATTRIBUTE, Boolean.TRUE);
            return super.handle(request, response, callback);
        }
    }
}
