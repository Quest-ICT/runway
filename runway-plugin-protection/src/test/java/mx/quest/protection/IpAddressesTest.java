package mx.quest.protection;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** One canonical form for every way to write an address or a range, and the client an address belongs to. */
class IpAddressesTest {

    @Test
    void everyWrittenFormOfAnAddressOrRangeHasOneCanonicalForm() {
        Map<String, List<String>> forms = Map.of(
                "203.0.113.7", List.of("203.0.113.7", " 203.0.113.7 ", "::ffff:203.0.113.7", "[::FFFF:cb00:7107]",
                        "203.0.113.7/32", "::ffff:203.0.113.7/128", "203.0.28935"),
                "10.0.0.1", List.of("10.0.0.1", "10.1"),
                "2001:db8::1", List.of("2001:db8::1", "2001:DB8::1", "2001:0db8:0000::0001", "2001:db8:0:0:0:0:0:1",
                        "[2001:db8:0:0:0:0:0:1]", "[2001:db8::1%eth0]", "2001:db8::1%2", "2001:db8::1/128"),
                "2001:db8:0:1::", List.of("2001:db8:0:1:0:0:0:0", "[2001:db8:0:1::]"),
                "2001:db8:0:1:1:1:1:1", List.of("2001:db8::1:1:1:1:1"),
                "2001:0:0:1::1", List.of("2001:0:0:1:0:0:0:1"),
                "::1", List.of("0:0:0:0:0:0:0:1", "[::1]"),
                "203.0.113.0/24", List.of("203.0.113.0/24", "203.0.113.9/24", "::ffff:203.0.113.0/120"),
                "2001:db8::/32", List.of("2001:DB8::/32", "2001:db8:1:2::3/32", "[2001:db8::]/32", "2001:db8:0::/ 32"),
                "::/0", List.of("::/0", "2001:db8::/0"));
        forms.forEach((canonical, written) -> written.forEach(text -> assertThat(IpAddresses.canonical(text)).as(text)
                .isEqualTo(canonical)));
    }

    @Test
    void whatIsNeitherAnAddressNorARangeHasNone() {
        for (String text : List.of("", " ", "example.com", "localhost", "999.1.1.1", "1.2.3.4.5", "2001:db8::/129",
                "203.0.113.0/33", "203.0.113.0/-1", "203.0.113.0/", "203.0.113.0/x", "/24", "[", "::ffff:10.0.0.0/90",
                "2001:db8:::1")) {
            assertThat(IpAddresses.canonical(text)).as("'" + text + "'").isNull();
        }
        assertThat(IpAddresses.canonical(null)).isNull();
    }

    @Test
    void anIpv6ClientIsItsNetworkExceptWhereOneNetworkHoldsUnrelatedHosts() {
        Map<String, IpAddresses.Client> clients = Map.of(
                "203.0.113.7", new IpAddresses.Client("203.0.113.7", "203.0.113.7"),
                "::ffff:203.0.113.7", new IpAddresses.Client("203.0.113.7", "203.0.113.7"),
                "[2001:db8:1:2:aaaa:0:0:7]", new IpAddresses.Client("2001:db8:1:2:aaaa::7", "2001:db8:1:2::/64"),
                "2001:db8::7", new IpAddresses.Client("2001:db8::7", "2001:db8::/64"),
                "::1", new IpAddresses.Client("::1", "::1"),
                "[fe80::7%eth0]", new IpAddresses.Client("fe80::7", "fe80::7"),
                "64:ff9b::cb00:7107", new IpAddresses.Client("64:ff9b::cb00:7107", "64:ff9b::cb00:7107"),
                "not an address", new IpAddresses.Client("not an address", "not an address"));
        clients.forEach((ip, client) -> assertThat(IpAddresses.client(ip)).as(ip).isEqualTo(client));
    }

    @Test
    void aRangeEndsWhereItsHostBitsAreAllSet() {
        assertThat(IpAddresses.ends("203.0.112.0/23")).containsExactly("203.0.112.0", "203.0.113.255");
        assertThat(IpAddresses.ends("2001:db8:1:2::/64")).containsExactly("2001:db8:1:2::",
                "2001:db8:1:2:ffff:ffff:ffff:ffff");
    }
}
