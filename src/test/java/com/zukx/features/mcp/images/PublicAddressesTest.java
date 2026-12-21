package com.zukx.features.mcp.images;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet6Address;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

/** Which addresses the server may download from. Everything that is not plainly public is not. */
class PublicAddressesTest {
  @Test
  void refusesEveryInternalIpv4Range() throws Exception {
    for (String address :
        new String[] {
          "0.0.0.0",
          "0.1.2.3",
          "10.0.0.1",
          "10.255.255.255",
          "100.64.0.1",
          "100.127.255.254",
          "127.0.0.1",
          "127.255.255.255",
          "168.63.129.16",
          "169.254.0.1",
          "169.254.169.254",
          "172.16.0.1",
          "172.31.255.255",
          "192.0.0.8",
          "192.0.2.1",
          "192.88.99.1",
          "192.168.0.1",
          "192.168.255.255",
          "198.18.0.1",
          "198.19.255.255",
          "198.51.100.7",
          "203.0.113.9",
          "224.0.0.1",
          "239.255.255.250",
          "240.0.0.1",
          "255.255.255.255"
        }) {
      assertFalse(isPublic(address), address);
    }
  }

  @Test
  void allowsPublicIpv4IncludingTheNeighboursOfInternalRanges() throws Exception {
    for (String address :
        new String[] {
          "1.1.1.1",
          "8.8.8.8",
          "9.255.255.255",
          "11.0.0.1",
          "100.63.255.255",
          "100.128.0.1",
          "126.255.255.255",
          "128.0.0.1",
          "169.253.255.255",
          "172.15.255.255",
          "172.32.0.1",
          "192.167.255.255",
          "192.169.0.1",
          "198.17.255.255",
          "198.20.0.1",
          "223.255.255.254"
        }) {
      assertTrue(isPublic(address), address);
    }
  }

  @Test
  void refusesEveryIpv6FormThatIsNotGlobalUnicast() throws Exception {
    for (String address :
        new String[] {
          "::",
          "::1",
          "fc00::1",
          "fd12:3456:789a::1",
          "fd00:ec2::254",
          "fe80::1",
          "fec0::1",
          "ff02::1",
          "::ffff:127.0.0.1",
          "::ffff:10.0.0.1",
          "::ffff:169.254.169.254",
          "::ffff:192.168.1.1",
          "::127.0.0.1",
          "64:ff9b::7f00:1",
          "64:ff9b::a9fe:a9fe",
          "64:ff9b:1::1",
          "100::1",
          "2001::1",
          "2001:db8::1",
          "2001:10::1",
          "2001:20::1",
          "2002:7f00:1::1",
          "2002:a9fe:a9fe::1",
          "3fff::1",
          "4000::1"
        }) {
      assertFalse(isPublic(address), address);
    }
  }

  @Test
  void refusesAnIpv4MappedAddressEvenWhenJavaKeepsItAsIpv6() throws Exception {
    byte[] mapped = new byte[16];
    mapped[10] = (byte) 0xff;
    mapped[11] = (byte) 0xff;
    mapped[12] = 127;
    mapped[15] = 1;
    assertFalse(PublicAddresses.isPublic(Inet6Address.getByAddress(null, mapped, -1)));
  }

  @Test
  void allowsGlobalUnicastIpv6() throws Exception {
    for (String address :
        new String[] {"2606:4700:4700::1111", "2a00:1450:4009::64", "2001:4860:4860::8888"}) {
      assertTrue(isPublic(address), address);
    }
  }

  private static boolean isPublic(String literal) throws Exception {
    // A literal address is parsed, not looked up.
    return PublicAddresses.isPublic(InetAddress.getByName(literal));
  }
}
