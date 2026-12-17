package mx.quest.runway.api;

import java.net.InetAddress;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The admin API's settings ({@code runway.api.*}).
 *
 * <p>{@code runway.api.listen} is the loopback listener: {@code host:port} with a
 * literal loopback address ({@code 127.0.0.1:8091}, {@code [::1]:8091}), or {@code off}. "Local" access means a
 * request that arrived on this listener, never a request whose client address looks local: behind a reverse proxy
 * on the same host every visitor arrives from {@code 127.0.0.1}. A non-loopback address is refused at startup,
 * because a token without source CIDRs would then be reachable from the network.
 */
@ConfigurationProperties(prefix = "runway.api")
public class RunwayApiProperties {

    /** The loopback listener, {@code host:port}, or {@code off}. Port {@code 0} picks a free port (tests). */
    private String listen = "127.0.0.1:8091";

    /** The largest JSON request body the API reads, in bytes. */
    private long maxJsonBytes = 1024 * 1024;

    /** Per-kind caps on admin API uploads, apart from the console's own limits. */
    private final UploadCaps maxUploadBytes = new UploadCaps();

    public UploadCaps getMaxUploadBytes() {
        return maxUploadBytes;
    }

    /**
     * The largest file an upload session of each kind may carry ({@code runway.api.max-upload-bytes.*}). Checked when
     * the session is opened and on every chunk. They never feed the console's multipart limit, so raising one for the
     * API widens no console form. A cap must be positive: unlimited is refused.
     */
    public static class UploadCaps {
        private long backup = 4L * 1024 * 1024 * 1024;
        private long plugin = 256L * 1024 * 1024;
        private long siteTemplate = 64L * 1024 * 1024;
        private long staticFile = 25L * 1024 * 1024;
        private long document = 25L * 1024 * 1024;
        private long iconSvg = 256L * 1024;

        public long getBackup() { return backup; }
        public void setBackup(long backup) { this.backup = backup; }
        public long getPlugin() { return plugin; }
        public void setPlugin(long plugin) { this.plugin = plugin; }
        public long getSiteTemplate() { return siteTemplate; }
        public void setSiteTemplate(long siteTemplate) { this.siteTemplate = siteTemplate; }
        public long getStaticFile() { return staticFile; }
        public void setStaticFile(long staticFile) { this.staticFile = staticFile; }
        public long getDocument() { return document; }
        public void setDocument(long document) { this.document = document; }
        public long getIconSvg() { return iconSvg; }
        public void setIconSvg(long iconSvg) { this.iconSvg = iconSvg; }

        /**
         * Refuses a cap below 1 at startup: unlimited (or zero) is not a setting for the API.
         */
        public void validate() {
            for (String kind : java.util.List.of("backup", "plugin", "site-template", "static-file", "document",
                    "icon-svg")) {
                if (forKind(kind) < 1) {
                    throw new IllegalStateException("runway.api.max-upload-bytes." + kind + " must be at least 1, not "
                            + forKind(kind) + ": the admin API takes no unlimited uploads");
                }
            }
        }

        /** The cap for an upload kind's name ({@code backup}, {@code site-template}, …). */
        public long forKind(String kind) {
            return switch (kind) {
                case "backup" -> backup;
                case "plugin" -> plugin;
                case "site-template" -> siteTemplate;
                case "static-file" -> staticFile;
                case "document" -> document;
                case "icon-svg" -> iconSvg;
                default -> throw new IllegalArgumentException("unknown upload kind " + kind);
            };
        }
    }

    public String getListen() {
        return listen;
    }

    public void setListen(String listen) {
        this.listen = listen;
    }

    public long getMaxJsonBytes() {
        return maxJsonBytes;
    }

    public void setMaxJsonBytes(long maxJsonBytes) {
        this.maxJsonBytes = maxJsonBytes;
    }

    /**
     * The parsed listener address, or {@code null} when {@code listen} is {@code off} or blank.
     *
     * @throws IllegalStateException when the value is malformed or the host is not a literal loopback address
     */
    public Listen listenAddress() {
        String value = listen == null ? "" : listen.trim();
        if (value.isEmpty() || value.toLowerCase(Locale.ROOT).equals("off")) {
            return null;
        }
        int colon = value.lastIndexOf(':');
        if (colon <= 0 || colon == value.length() - 1) {
            throw new IllegalStateException("runway.api.listen must be host:port or off, not '" + value + "'");
        }
        String host = value.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        int port;
        try {
            port = Integer.parseInt(value.substring(colon + 1));
        } catch (NumberFormatException e) {
            throw new IllegalStateException("runway.api.listen has a port that is not a number: '" + value + "'");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalStateException("runway.api.listen has a port out of range: '" + value + "'");
        }
        if (!isLiteralLoopback(host)) {
            throw new IllegalStateException("runway.api.listen must bind a loopback address such as 127.0.0.1 or "
                    + "[::1], not '" + host + "': tokens without source CIDRs are accepted only on this listener");
        }
        return new Listen(host, port);
    }

    /**
     * Whether {@code host} is an IP literal in the loopback range. Names are refused, so no resolver can turn the
     * listener into a network one.
     */
    static boolean isLiteralLoopback(String host) {
        boolean ipv4Shape = host.chars().allMatch(c -> c == '.' || Character.isDigit(c));
        if (host.isEmpty() || !(ipv4Shape || host.indexOf(':') >= 0)) {
            return false;
        }
        try {
            return InetAddress.ofLiteral(host).isLoopbackAddress();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** A parsed listener address: a loopback IP literal and a port ({@code 0} = any free port). */
    public record Listen(String host, int port) {
    }
}
