package com.ts10.inspector.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardThemeModeTest {
    @Test fun `android dark mode always wins`() =
        assertTrue(automaticDashboardDark(systemDark = true))

    @Test fun `CAN exterior lights switch to dark before android does`() =
        assertTrue(automaticDashboardDark(systemDark = false, exteriorLightsOn = true))

    @Test fun `stays light with android light and lights off`() =
        assertFalse(automaticDashboardDark(systemDark = false, exteriorLightsOn = false))
}
