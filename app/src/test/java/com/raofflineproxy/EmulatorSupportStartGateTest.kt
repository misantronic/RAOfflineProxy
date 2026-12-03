package com.raofflineproxy

import com.raofflineproxy.ui.Emulator
import com.raofflineproxy.ui.EmulatorState
import com.raofflineproxy.ui.EmulatorSupport
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmulatorSupportStartGateTest {
    @Test
    fun noEmulatorAndNoArgosy_cannotStart() {
        assertFalse(EmulatorSupport.NONE.canStartProxy)
    }

    @Test
    fun argosyOnly_canStartWithoutEnabledEmulator() {
        val support = EmulatorSupport(EmulatorSupport.NONE.states, argosyInstalled = true)
        assertFalse(support.hasAnyEnabled)
        assertTrue(support.canStartProxy)
    }

    @Test
    fun retroArchAlone_hasAPatchFallback() {
        assertFalse(enabledOnly(Emulator.RetroArch).hasAnyEnabledWithoutPatchFallback)
    }

    @Test
    fun otherConfigFileEmulators_haveNoPatchFallback() {
        assertTrue(enabledOnly(Emulator.RetroArch, Emulator.Dolphin).hasAnyEnabledWithoutPatchFallback)
        assertTrue(enabledOnly(Emulator.Ppsspp).hasAnyEnabledWithoutPatchFallback)
    }

    @Test
    fun broadcastEmulators_needNoPatchFallback() {
        assertFalse(enabledOnly(Emulator.Armsx2).hasAnyEnabledWithoutPatchFallback)
    }

    private fun enabledOnly(vararg emulators: Emulator) = EmulatorSupport(
        Emulator.entries.map { EmulatorState(it, installed = it in emulators, enabled = it in emulators) }
    )
}
