package com.gathin.tvhome;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LockBridgeReceiverTest {

    @Test public void contractConstantsMatchBridgeProtocol() {
        assertEquals("com.gathin.tvhome.action.BRIDGE_LOCK", LockBridgeReceiver.ACTION_BRIDGE_LOCK);
        assertEquals("com.gathin.tvhome.action.BRIDGE_UNLOCK", LockBridgeReceiver.ACTION_BRIDGE_UNLOCK);
        assertEquals("com.gathin.tvhome.action.BRIDGE_QUERY_STATE", LockBridgeReceiver.ACTION_BRIDGE_QUERY_STATE);
        assertEquals("com.gathin.tvhome.action.LOCK_STATE_CHANGED", LockBridgeReceiver.ACTION_LOCK_STATE_CHANGED);
        assertEquals("locked", LockBridgeReceiver.EXTRA_LOCKED);
        assertEquals("has_pin", LockBridgeReceiver.EXTRA_HAS_PIN);
    }

    @Test public void parseCommandRecognizesBridgeActionsOnly() {
        assertEquals(LockBridgeReceiver.Command.LOCK,
                LockBridgeReceiver.parseCommand(LockBridgeReceiver.ACTION_BRIDGE_LOCK));
        assertEquals(LockBridgeReceiver.Command.UNLOCK,
                LockBridgeReceiver.parseCommand(LockBridgeReceiver.ACTION_BRIDGE_UNLOCK));
        assertEquals(LockBridgeReceiver.Command.QUERY_STATE,
                LockBridgeReceiver.parseCommand(LockBridgeReceiver.ACTION_BRIDGE_QUERY_STATE));

        // ADB-only actions and unknown/null actions must not map to bridge commands.
        assertEquals(LockBridgeReceiver.Command.NONE,
                LockBridgeReceiver.parseCommand(LockControlReceiver.ACTION_LOCK));
        assertEquals(LockBridgeReceiver.Command.NONE,
                LockBridgeReceiver.parseCommand(LockControlReceiver.ACTION_UNLOCK));
        assertEquals(LockBridgeReceiver.Command.NONE,
                LockBridgeReceiver.parseCommand(LockControlReceiver.ACTION_CLEAR_PIN));
        assertEquals(LockBridgeReceiver.Command.NONE,
                LockBridgeReceiver.parseCommand(LockControlReceiver.ACTION_SET_PIN));
        assertEquals(LockBridgeReceiver.Command.NONE, LockBridgeReceiver.parseCommand(""));
        assertEquals(LockBridgeReceiver.Command.NONE, LockBridgeReceiver.parseCommand(null));
    }

    @Test public void bridgePackageAndPermissionDeriveFromApplicationId() {
        assertEquals("com.nosabecom.auroratv.bridge",
                LockBridgeReceiver.bridgePackage("com.nosabecom.auroratv"));
        assertEquals("com.nosabecom.auroratv.bridge.LockStateReceiver",
                LockBridgeReceiver.bridgeReceiverClass("com.nosabecom.auroratv"));
        assertEquals("com.nosabecom.auroratv.permission.LOCK_CONTROL",
                LockBridgeReceiver.controlPermission("com.nosabecom.auroratv"));
        assertEquals("", LockBridgeReceiver.bridgePackage(""));
        assertEquals("", LockBridgeReceiver.bridgePackage(null));
        assertEquals("", LockBridgeReceiver.bridgeReceiverClass(""));
        assertEquals("", LockBridgeReceiver.bridgeReceiverClass(null));
        assertEquals("", LockBridgeReceiver.controlPermission(""));
        assertEquals("", LockBridgeReceiver.controlPermission(null));
    }

    @Test public void bringHomeOnUnlockRunsOnlyWhenTvWasPreviouslyLocked() {
        assertTrue(LockBridgeReceiver.shouldBringHomeOnUnlock(true));
        assertFalse(LockBridgeReceiver.shouldBringHomeOnUnlock(false));
    }

    @Test public void nullGuardsDoNotThrow() {
        LockBridgeReceiver receiver = new LockBridgeReceiver();
        receiver.onReceive(null, null);
        LockBridgeReceiver.broadcastState(null);
    }
}
