package io.paila.bridge.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PowerGuardActivityTest {

    @Test
    fun `formatUnpluggedWhatHappens omits timer in cap-only mode`() {
        assertEquals(
            "Ohne Strom schaltet das Tablet bei 40% Akku automatisch aus, um den Akku zu schonen.",
            PowerGuardActivity.formatUnpluggedWhatHappens(remainingSec = 0, shutdownCapPct = 40, german = true)
        )
        assertEquals(
            "Without power, this tablet will shut down automatically at 40% battery to protect the battery.",
            PowerGuardActivity.formatUnpluggedWhatHappens(remainingSec = 0, shutdownCapPct = 40, german = false)
        )
    }

    @Test
    fun `formatUnpluggedWhatHappens shows rounded minutes when timer is active`() {
        assertEquals(
            "Ohne Strom schaltet das Tablet in ca. 60 Min. (oder bei 40% Akku) automatisch aus, um den Akku zu schonen.",
            PowerGuardActivity.formatUnpluggedWhatHappens(remainingSec = 3600, shutdownCapPct = 40, german = true)
        )
        assertEquals(
            "Without power, this tablet will shut down automatically in about 1 min (or at 40% battery) to protect the battery.",
            PowerGuardActivity.formatUnpluggedWhatHappens(remainingSec = 15, shutdownCapPct = 40, german = false)
        )
    }
}
