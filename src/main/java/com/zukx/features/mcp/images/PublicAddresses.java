package com.zukx.features.mcp.images;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * Whether an address is on the public internet. IPv4 is public unless it is in a special-purpose
 * range; IPv6 only if it is global unicast and not a range that wraps or documents something else.
 */
final class PublicAddresses {
  private static final List<Range> SPECIAL_IPV4 =
      ranges(
          "0.0.0.0/8", // "this network"
          "10.0.0.0/8", // private
          "100.64.0.0/10", // carrier-grade NAT
          "127.0.0.0/8", // loopback
          "168.63.129.16/32", // a cloud platform's host services, in public space
          "169.254.0.0/16", // link-local, including cloud metadata
          "172.16.0.0/12", // private
          "192.0.0.0/24", // protocol assignments
          "192.0.2.0/24", // documentation
          "192.88.99.0/24", // 6to4 relays
          "192.168.0.0/16", // private
          "198.18.0.0/15", // benchmarking
          "198.51.100.0/24", // documentation
          "203.0.113.0/24", // documentation
          "224.0.0.0/4", // multicast
          "240.0.0.0/4"); // reserved and broadcast
  // Loopback (::1), unique local (fc00::/7), link-local (fe80::/10), multicast (ff00::/8) and
  // NAT64 (64:ff9b::/96) are all outside this.
  private static final Range GLOBAL_IPV6 = Range.of("2000::/3");
  private static final List<Range> SPECIAL_IPV6 =
      ranges(
          "2001::/23", // protocol assignments, including Teredo
          "2001:db8::/32", // documentation
          "2002::/16", // 6to4, which carries an IPv4 address
          "3fff::/20"); // documentation

  private PublicAddresses() {}

  static boolean isPublic(InetAddress address) {
    byte[] bytes = address.getAddress();
    if (bytes.length == 16 && isMappedIpv4(bytes)) {
      bytes = Arrays.copyOfRange(bytes, 12, 16);
    }
    byte[] checked = bytes;
    if (checked.length == 4) {
      return SPECIAL_IPV4.stream().noneMatch(range -> range.contains(checked));
    }
    return GLOBAL_IPV6.contains(checked)
        && SPECIAL_IPV6.stream().noneMatch(range -> range.contains(checked));
  }

  private static boolean isMappedIpv4(byte[] bytes) {
    for (int i = 0; i < 10; i++) {
      if (bytes[i] != 0) {
        return false;
      }
    }
    return bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff;
  }

  private static List<Range> ranges(String... cidrs) {
    return Stream.of(cidrs).map(Range::of).toList();
  }

  private record Range(byte[] prefix, int bits) {
    static Range of(String cidr) {
      int slash = cidr.indexOf('/');
      try {
        // A literal address is parsed, not looked up.
        return new Range(
            InetAddress.getByName(cidr.substring(0, slash)).getAddress(),
            Integer.parseInt(cidr.substring(slash + 1)));
      } catch (UnknownHostException malformed) {
        throw new IllegalArgumentException(cidr, malformed);
      }
    }

    boolean contains(byte[] address) {
      if (address.length != prefix.length) {
        return false;
      }
      for (int bit = 0; bit < bits; bit++) {
        int mask = 0x80 >>> (bit % 8);
        if ((address[bit / 8] & mask) != (prefix[bit / 8] & mask)) {
          return false;
        }
      }
      return true;
    }
  }
}
