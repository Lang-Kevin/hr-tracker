package com.kevin.hrtracker.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class WidgetVariantTest {

    private fun text(variant: WidgetVariant, bpm: Int?, zone: Int?, elapsed: String) =
        widgetNotificationText(
            variant, bpm, zone, elapsed,
            bpmFormat = "%1\$s BPM", zoneFormat = "Zone %1\$d", belowZoneText = "< Z1"
        )

    @Test
    fun `standard zeigt unter-zone-1-text`() {
        assertEquals(
            "82 BPM  •  < Z1  •  00:01:00",
            text(WidgetVariant.STANDARD, 82, 0, "00:01:00")
        )
    }

    @Test
    fun `minimal zeigt nur bpm`() {
        assertEquals(
            "142 BPM",
            text(WidgetVariant.MINIMAL, 142, 3, "00:12:04")
        )
    }

    @Test
    fun `standard zeigt bpm zone und dauer`() {
        assertEquals(
            "142 BPM  •  Zone 3  •  00:12:04",
            text(WidgetVariant.STANDARD, 142, 3, "00:12:04")
        )
    }

    @Test
    fun `zone stellt die zone voran`() {
        assertEquals(
            "Zone 3  •  142 BPM",
            text(WidgetVariant.ZONE, 142, 3, "00:12:04")
        )
    }

    @Test
    fun `timer stellt die dauer voran`() {
        assertEquals(
            "00:12:04  •  142 BPM",
            text(WidgetVariant.TIMER, 142, 3, "00:12:04")
        )
    }

    @Test
    fun `ohne bpm steht ein platzhalter`() {
        assertEquals(
            "-- BPM",
            text(WidgetVariant.MINIMAL, null, null, "00:00:00")
        )
    }

    @Test
    fun `ohne zone entfaellt das zonen-segment`() {
        assertEquals(
            "142 BPM  •  00:12:04",
            text(WidgetVariant.STANDARD, 142, null, "00:12:04")
        )
        assertEquals(
            "142 BPM",
            text(WidgetVariant.ZONE, 142, null, "00:12:04")
        )
    }
}
