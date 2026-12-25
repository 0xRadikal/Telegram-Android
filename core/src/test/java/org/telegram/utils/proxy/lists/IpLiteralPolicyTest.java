package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class IpLiteralPolicyTest {

    private static void forbidden(String... hosts) {
        for (String h : hosts) assertTrue("should be forbidden: " + h, IpLiteralPolicy.isForbidden(h));
    }

    private static void allowed(String... hosts) {
        for (String h : hosts) assertFalse("should be allowed: " + h, IpLiteralPolicy.isForbidden(h));
    }

    @Test public void publicAddressesAndNames() {
        allowed("89.124.95.185", "8.8.8.8", "my.silvpn.su", "ams2.tlgfast.com", "2001:4860:4860::8888", "[2a00:1450::1]",
                "100.63.255.255", "100.128.0.0", "172.15.0.1", "172.32.0.1", "203.0.113.10", "example.1x");
    }

    @Test public void privateAndSpecialIpv4() {
        forbidden("0.0.0.0", "10.1.2.3", "100.64.0.1", "127.0.0.1", "169.254.1.1", "172.16.0.1", "172.31.255.255",
                "192.168.1.1", "224.0.0.1", "239.255.255.250", "240.0.0.1", "255.255.255.255");
    }

    @Test public void shorthandAndNonStrictIpv4() {
        forbidden("127.1", "0x7f.1", "2130706433", "0177.0.0.1", "127.000.0.1", "1.2.3.4.5", "localhost.0x1", "a.b.123");
    }

    @Test public void ipv6Specials() {
        forbidden("::", "::1", "[::1]", "fe80::1", "fe80::1%eth0", "fc00::1", "fd12:3456::1", "fec0::1", "ff02::1",
                "::ffff:10.0.0.1", "::ffff:a00:1", "::10.0.0.1", "64:ff9b::10.0.0.1", "64:ff9b:1::1", "2002:a00:1::1",
                "1::2::3", "gggg::1", ":::", "");
        allowed("::ffff:8.8.8.8", "64:ff9b::808:808", "2002:808:808::1");
    }
}
