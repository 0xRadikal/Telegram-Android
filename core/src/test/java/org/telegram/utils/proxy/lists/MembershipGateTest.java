package org.telegram.utils.proxy.lists;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.utils.proxy.lists.MembershipGate.Gate;
import org.telegram.utils.proxy.lists.MembershipGate.Membership;

public class MembershipGateTest {

    @Test public void pausedOnlyWhenEnforcedAndLeft() {
        assertFalse(MembershipGate.isPaused(Gate.OPEN, Membership.LEFT));
        assertTrue(MembershipGate.isPaused(Gate.MEMBERS, Membership.LEFT));
        assertTrue(MembershipGate.isPaused(Gate.PAID, Membership.LEFT));
        assertFalse(MembershipGate.isPaused(Gate.MEMBERS, Membership.UNKNOWN));   // fail open (offline)
        assertFalse(MembershipGate.isPaused(Gate.PAID, Membership.MEMBER));
    }

    @Test public void personalUrlRevocation() {
        assertTrue(MembershipGate.isAccessEnded(Gate.PERSONAL, 403));
        assertTrue(MembershipGate.isAccessEnded(Gate.PERSONAL, 401));
        assertFalse(MembershipGate.isAccessEnded(Gate.PERSONAL, 500));
        assertFalse(MembershipGate.isAccessEnded(Gate.OPEN, 403));                // an open list's 403 is a server error
    }

    /** v2.4 fix: sharing must never leak a personal URL or a private invite. */
    @Test public void listReferenceInSharesOnlyForOpenNonPersonal() {
        assertTrue(MembershipGate.mayShareListReference(Gate.OPEN, false));
        assertFalse(MembershipGate.mayShareListReference(Gate.OPEN, true));
        assertFalse(MembershipGate.mayShareListReference(Gate.PERSONAL, false));
        assertFalse(MembershipGate.mayShareListReference(Gate.MEMBERS, false));
        assertFalse(MembershipGate.mayShareListReference(Gate.PAID, false));
    }
}
