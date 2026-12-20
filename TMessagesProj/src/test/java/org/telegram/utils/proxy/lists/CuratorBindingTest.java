package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CuratorBindingTest {

    private static final String URL = "https://raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/subscription/fast.txt";

    @Test public void descriptionPrefixAtSegmentBoundary() {
        assertTrue(CuratorBinding.aboutConfirms("Free proxies:\nraw.githubusercontent.com/0xRadikal", URL));
        assertTrue(CuratorBinding.aboutConfirms("see https://RAW.githubusercontent.com/0xRadikal/Free-Telegram-Proxy.", URL));
        assertTrue(CuratorBinding.aboutConfirms("raw.githubusercontent.com/0xRadikal/", URL));
        assertTrue(CuratorBinding.aboutConfirms("(raw.githubusercontent.com/0xRadikal/Free-Telegram-Proxy/main/subscription/fast.txt)", URL));
    }

    @Test public void partialSegmentHostOnlyAndCaseOfPathDoNotConfirm() {
        assertFalse(CuratorBinding.aboutConfirms("raw.githubusercontent.com/0x", URL));          // "0x" ≠ segment "0xRadikal"
        assertFalse(CuratorBinding.aboutConfirms("raw.githubusercontent.com", URL));             // host only
        assertFalse(CuratorBinding.aboutConfirms("raw.githubusercontent.com/", URL));            // no segment
        assertFalse(CuratorBinding.aboutConfirms("raw.githubusercontent.com/0xradikal", URL));   // path is case-sensitive
        assertFalse(CuratorBinding.aboutConfirms("evil.example/raw.githubusercontent.com/0xRadikal", URL));
    }

    @Test public void pinnedPostWithListLinkOrUrl() {
        assertTrue(CuratorBinding.pinnedConfirms("Add our list: tg://proxy?list=" + QueryParams.encode(URL) + "&name=Fast", URL));
        assertTrue(CuratorBinding.pinnedConfirms("Add our list: https://t.me/proxy?list=" + QueryParams.encode(URL), URL));
        // R176: the withdrawn form is the link of a username someone owns, not a list link.
        assertFalse(CuratorBinding.pinnedConfirms("Add our list: https://t.me/proxylist?url=" + QueryParams.encode(URL), URL));
        assertTrue(CuratorBinding.pinnedConfirms("Raw list: " + URL, URL));
        assertFalse(CuratorBinding.pinnedConfirms("Raw list: https://raw.githubusercontent.com/0xRadikal/other.txt", URL));
    }

    @Test public void twoWayBinding() {
        // Card posted (or originally posted) by the declared channel.
        assertTrue(CuratorBinding.verified("Raydikalx", "raydikalx", "Raydikalx", null, null, URL));
        // Declared channel differs from the channel being checked: never verified.
        assertFalse(CuratorBinding.verified("SomeoneElse", "Raydikalx", "Raydikalx", "raw.githubusercontent.com/0xRadikal", null, URL));
        // No declaration: a channel cannot claim someone else's list.
        assertFalse(CuratorBinding.verified(null, "Raydikalx", "Raydikalx", "raw.githubusercontent.com/0xRadikal", null, URL));
        // Declared + description confirms.
        assertTrue(CuratorBinding.verified("Raydikalx", "Raydikalx", null, "raw.githubusercontent.com/0xRadikal", null, URL));
        // Posted by another channel and no confirmation.
        assertFalse(CuratorBinding.verified("Raydikalx", "Raydikalx", "Copycat", null, null, URL));
    }

    @Test public void theReasonSaysHowTheChannelConfirmed() {
        final String about = "raw.githubusercontent.com/0xRadikal";
        final String pinned = "Our list: " + URL;
        assertEquals(CuratorBinding.BY_POST, CuratorBinding.reason("Raydikalx", "raydikalx", "RAYDIKALX", about, pinned, URL));
        assertEquals(CuratorBinding.BY_ABOUT, CuratorBinding.reason("Raydikalx", "Raydikalx", null, about, pinned, URL));
        assertEquals(CuratorBinding.BY_PINNED, CuratorBinding.reason("Raydikalx", "Raydikalx", "Copycat", "no link here", pinned, URL));
        assertNull(CuratorBinding.reason("Raydikalx", "Raydikalx", null, "no link here", "nor here", URL));
        assertNull(CuratorBinding.reason("Raydikalx", "Other", "Other", about, pinned, URL));   // not the declared channel
    }
}
