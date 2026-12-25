package mx.quest.protection;

import java.net.InetAddress;

/**
 * The one written form of an address or range that the blocklist, the rate limiter and the login lockout compare. The
 * same address reaches them in several forms: an operator types {@code 2001:db8::1}, Jetty reports the same peer as
 * {@code [2001:db8:0:0:0:0:0:1]}, a proxy may add upper case or a zone. Every key and every lookup therefore goes
 * through {@link #canonical(String)} or {@link #client(String)}.
 *
 * <p>The canonical form is dotted decimal for IPv4, and for IPv6 lower case without leading zeros, with the longest
 * run of zero groups written {@code ::} (RFC 5952), no brackets and no zone. An IPv4-mapped IPv6 address or range is
 * the IPv4 one it holds. A range has its host bits cleared, and a range of one address is that address.
 *
 * <p>Literals only: nothing here resolves a name. A plain dotted IPv4 address, the common case on the request path,
 * is recognized without parsing it.
 */
final class IpAddresses {

    /** The bits in front of the IPv4 part of an IPv4-mapped IPv6 address. */
    private static final int MAPPED_BITS = 96;

    private IpAddresses() {
    }

    /**
     * One client of the server, as a request's address names it.
     *
     * @param address the canonical address, or the trimmed text when it is not an address
     * @param key     what the client is counted under: its IPv4 address, or its IPv6 {@code /64} network
     */
    record Client(String address, String key) {
    }

    /**
     * The client behind {@code ip}. An IPv6 client is counted as its {@code /64}: that is the smallest network a
     * customer gets, and every address in it is that customer's to use, so counting single addresses would let one
     * client start afresh with each request. Loopback, link-local addresses and the {@code 64:ff9b} translation
     * prefixes are counted one by one: there, one {@code /64} holds unrelated hosts.
     */
    static Client client(String ip) {
        if (ip == null) {
            return new Client("", "");
        }
        if (isDottedQuad(ip)) {
            return new Client(ip, ip);
        }
        byte[] bytes = bytes(ip);
        if (bytes == null) {
            String text = ip.trim();
            return new Client(text, text);
        }
        String address = format(bytes);
        if (bytes.length == 4 || !oneCustomerPerNetwork(bytes)) {
            return new Client(address, address);
        }
        return new Client(address, format(masked(bytes, 64)) + "/64");
    }

    /** The canonical form of an address or range, or {@code null} when {@code text} is neither. */
    static String canonical(String text) {
        if (text == null) {
            return null;
        }
        if (isDottedQuad(text)) {
            return text;
        }
        int slash = text.indexOf('/');
        String host = slash < 0 ? text : text.substring(0, slash);
        byte[] bytes = bytes(host);
        if (bytes == null) {
            return null;
        }
        if (slash < 0) {
            return format(bytes);
        }
        int prefix;
        try {
            prefix = Integer.parseInt(text.substring(slash + 1).trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
        if (bytes.length == 4 && host.indexOf(':') >= 0) {
            prefix -= MAPPED_BITS; // ::ffff:a.b.c.d/N is the IPv4 range /N-96
        }
        int width = bytes.length * 8;
        if (prefix < 0 || prefix > width) {
            return null;
        }
        String network = format(masked(bytes, prefix));
        return prefix == width ? network : network + "/" + prefix;
    }

    /** {@link #canonical(String)}, or the trimmed text when it is neither an address nor a range. */
    static String key(String text) {
        String canonical = canonical(text);
        return canonical != null ? canonical : text == null ? "" : text.trim();
    }

    /** Whether a canonical key is a range. */
    static boolean isRange(String key) {
        return key.indexOf('/') >= 0;
    }

    /** Whether a canonical address is loopback ({@code 127.0.0.0/8} or {@code ::1}). */
    static boolean isLoopback(String address) {
        return "::1".equals(address) || (address.startsWith("127.") && isDottedQuad(address));
    }

    /** The first and the last address of a canonical range. */
    static String[] ends(String range) {
        int slash = range.indexOf('/');
        byte[] last = bytes(range.substring(0, slash));
        int prefix = Integer.parseInt(range.substring(slash + 1));
        for (int bit = prefix; bit < last.length * 8; bit++) {
            last[bit / 8] |= (byte) (0x80 >> (bit % 8));
        }
        return new String[] {range.substring(0, slash), format(last)};
    }

    /** The bytes of an address literal, without its brackets and zone; {@code null} when it is not one. */
    static byte[] bytes(String literal) {
        String text = literal.trim();
        if (text.startsWith("[") && text.endsWith("]")) {
            text = text.substring(1, text.length() - 1);
        }
        int zone = text.indexOf('%');
        if (zone >= 0) {
            text = text.substring(0, zone);
        }
        if (text.isEmpty()) {
            return null;
        }
        try {
            return InetAddress.ofLiteral(text).getAddress(); // literal only: never resolves a name
        } catch (RuntimeException notALiteral) {
            return null;
        }
    }

    private static boolean oneCustomerPerNetwork(byte[] a) {
        boolean lowest = true; // ::/64 holds loopback and the unspecified address
        for (int i = 0; i < 8 && lowest; i++) {
            lowest = a[i] == 0;
        }
        boolean linkLocal = (a[0] & 0xFF) == 0xFE && (a[1] & 0xC0) == 0x80;
        boolean translated = a[0] == 0 && a[1] == 0x64 && (a[2] & 0xFF) == 0xFF && (a[3] & 0xFF) == 0x9B;
        return !lowest && !linkLocal && !translated;
    }

    /** Four decimal numbers from 0 to 255 without leading zeros: already canonical. */
    private static boolean isDottedQuad(String text) {
        int length = text.length();
        if (length < 7 || length > 15) {
            return false;
        }
        int dots = 0;
        int digits = 0;
        int value = 0;
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (c == '.') {
                if (digits == 0 || ++dots > 3) {
                    return false;
                }
                digits = 0;
                value = 0;
            } else if (c >= '0' && c <= '9') {
                if (digits > 0 && value == 0) {
                    return false; // a leading zero
                }
                value = value * 10 + (c - '0');
                if (++digits > 3 || value > 255) {
                    return false;
                }
            } else {
                return false;
            }
        }
        return dots == 3 && digits > 0;
    }

    private static byte[] masked(byte[] address, int prefix) {
        byte[] out = address.clone();
        for (int i = 0; i < out.length; i++) {
            int keep = Math.max(0, Math.min(8, prefix - i * 8));
            out[i] &= (byte) (0xFF << (8 - keep));
        }
        return out;
    }

    private static String format(byte[] a) {
        if (a.length == 4) {
            return (a[0] & 0xFF) + "." + (a[1] & 0xFF) + "." + (a[2] & 0xFF) + "." + (a[3] & 0xFF);
        }
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = (a[2 * i] & 0xFF) << 8 | (a[2 * i + 1] & 0xFF);
        }
        int zerosAt = -1; // the longest run of at least two zero groups, the first one on a tie
        int zeros = 1;
        for (int i = 0; i < 8; i++) {
            int end = i;
            while (end < 8 && groups[end] == 0) {
                end++;
            }
            if (end - i > zeros) {
                zerosAt = i;
                zeros = end - i;
            }
            i = Math.max(i, end - 1);
        }
        StringBuilder out = new StringBuilder(39);
        for (int i = 0; i < 8; i++) {
            if (i == zerosAt) {
                out.append("::");
                i += zeros - 1;
                continue;
            }
            if (i > 0 && out.charAt(out.length() - 1) != ':') {
                out.append(':');
            }
            out.append(Integer.toHexString(groups[i]));
        }
        return out.toString();
    }
}
