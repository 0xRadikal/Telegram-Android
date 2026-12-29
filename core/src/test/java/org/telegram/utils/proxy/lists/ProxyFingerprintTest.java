package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ProxyFingerprintTest {

    /** Same value as examples/README.md, computed independently with Python's hashlib + base64. */
    @Test public void matchesIndependentImplementation() {
        ProxyLink l = ProxyLink.parse("tg://proxy?server=melli.sincevidaokthen.co.uk&port=8443&secret=838619267a919dacbdef5e65f34a1043&name=x");
        assertEquals("mtproto|melli.sincevidaokthen.co.uk|8443|||838619267a919dacbdef5e65f34a1043", l.identity());
        assertEquals("pl_TZvV9A2yisbui_Ue", ProxyFingerprint.startParam(l.identity()));
    }

    @Test public void fitsBotStartParameterRules() {
        String p = ProxyFingerprint.startParam("web|example.com/path|0|||aabb");
        assertEquals(19, p.length());
        assertTrue(p.matches("[A-Za-z0-9_-]{1,64}"));
    }
}
