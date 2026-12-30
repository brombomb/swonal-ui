package com.swonal.kiosk.layout

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PanelTextTest {

    private fun panel(label: String, vararg widgets: LayoutWidget) = LayoutItem.Panel(label, widgets.map { LayoutItem.Widget(it) })

    @Test
    fun `a panel with the modes names the mode and the assist`() {
        val mode = panel("Mode", LayoutWidget.MODES, LayoutWidget.RECORDS)
        assertEquals("Mode: Standard + Spotter", PanelText.button(mode, "spotter", "BAR"))
        assertEquals("Mode: Chains + Burnout", PanelText.button(mode, "chains+burnout", "BAR"))
        assertEquals("Mode: Smart Flex", PanelText.button(mode, "smart_flex", null))
        assertEquals("Mode: Standard", PanelText.button(mode, "STANDARD", null))
        assertEquals("Mode: Rev Chains + Ecc", PanelText.button(mode, "reverse_chains_eccentric", null))
    }

    @Test
    fun `a panel with the attachment names it as its button does`() {
        val attachment = panel("Attachment", LayoutWidget.ATTACHMENT)
        assertEquals("Attachment: Handles", PanelText.button(attachment, "chains", "HANDLES"))
        assertEquals("Attachment: Straps", PanelText.button(attachment, "chains", "ANKLE_STRAPS"))
        assertEquals("Attachment: Rope", PanelText.button(attachment, null, "rope"))
    }

    @Test
    fun `with both, neither, or nothing known yet the name stands alone`() {
        assertEquals("Setup", PanelText.button(panel("Setup", LayoutWidget.MODES, LayoutWidget.ATTACHMENT), "chains", "BAR"))
        assertEquals("Menu", PanelText.button(panel("Menu", LayoutWidget.MENU), "chains", "BAR"))
        assertEquals("Mode", PanelText.button(panel("Mode", LayoutWidget.MODES), null, "BAR"))
        assertEquals("Attachment", PanelText.button(panel("Attachment", LayoutWidget.ATTACHMENT), "chains", ""))
    }
}
