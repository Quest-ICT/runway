package mx.quest.runway.net;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Locale;

/**
 * The one HTTP client behind the kernel's outgoing calls (the mail account's token endpoint, the identity providers), and
 * the rule for the addresses it may call. One client, because each brings a thread of its own.
 */
public final class OutboundHttp {

    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private static final class Holder {
        private static final HttpClient CLIENT = newClient();
    }

    private OutboundHttp() {
    }

    /** The shared client. It follows no redirect: a secret must go only to the address that was configured. */
    public static HttpClient client() {
        return Holder.CLIENT;
    }

    public static HttpClient newClient() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /**
     * {@code address} as one a secret may be sent to: absolute, with a host, without user info or fragment, and
     * {@code https}; plain {@code http} only to a loopback address, for a provider on the same machine or a test.
     *
     * @throws IllegalArgumentException saying what is wrong, without repeating the address
     */
    public static URI secure(String address) {
        URI uri;
        try {
            uri = new URI(address == null ? "" : address.strip());
        } catch (URISyntaxException notAnAddress) {
            throw new IllegalArgumentException("is not a valid URL");
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("must be a plain https URL with a host");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (scheme.equals("https") || scheme.equals("http") && isLoopback(uri.getHost())) {
            return uri;
        }
        throw new IllegalArgumentException("must use https (http is accepted only on this machine's loopback address)");
    }

    /** Whether {@code host} is written as this machine's own address. A name is never resolved. */
    public static boolean isLoopback(String host) {
        String literal = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (literal.equalsIgnoreCase("localhost")) {
            return true;
        }
        try {
            return InetAddress.ofLiteral(literal).isLoopbackAddress();
        } catch (IllegalArgumentException aName) {
            return false;
        }
    }
}
