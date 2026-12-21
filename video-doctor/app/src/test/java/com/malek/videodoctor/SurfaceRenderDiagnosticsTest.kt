package com.malek.videodoctor

import org.junit.Assert.assertEquals
import org.junit.Test

class SurfaceRenderDiagnosticsTest {
    @Test
    fun noRequestedFramesIsNotReportedAsFailureOrSuccess() {
        assertEquals(
            "لم تصل إطارات ضمن النطاق إلى مرحلة طلب العرض.",
            surfaceRenderVerdict(0L, 0L)
        )
    }

    @Test
    fun noRenderedCallbacksIsExplicitlyFlagged() {
        assertEquals(
            "لم تصل أي إشارة اكتمال عرض من Surface رغم طلب عرض الإطارات؛ تحقق من توافق المفكك والجهاز.",
            surfaceRenderVerdict(120L, 0L)
        )
    }

    @Test
    fun partialRenderedCallbacksAreReported() {
        assertEquals(
            "وصلت إشارات عرض لبعض الإطارات فقط؛ توجد فجوة بين طلبات العرض وإشعارات Surface أو أن بعض الإشعارات تأخرت.",
            surfaceRenderVerdict(120L, 119L)
        )
    }

    @Test
    fun extraRenderedCallbacksAreNotSilentlyAccepted() {
        assertEquals(
            "عدد إشعارات العرض تجاوز عدد طلبات العرض؛ توجد حالة عدم تطابق في العدّ ويجب عدم اعتبار الاختبار ناجحًا.",
            surfaceRenderVerdict(120L, 121L)
        )
    }

    @Test
    fun exactCallbackMatchIsReported() {
        assertEquals(
            "تطابق عدد إشعارات اكتمال العرض مع عدد طلبات العرض المسجلة.",
            surfaceRenderVerdict(120L, 120L)
        )
    }

    @Test
    fun frameRangeIncludesBothBoundariesButExcludesCodecConfig() {
        assertEquals(true, shouldRenderSurfaceFrame(1_000_000L, 1_000_000L, 2_000_000L, false))
        assertEquals(true, shouldRenderSurfaceFrame(2_000_000L, 1_000_000L, 2_000_000L, false))
        assertEquals(false, shouldRenderSurfaceFrame(999_999L, 1_000_000L, 2_000_000L, false))
        assertEquals(false, shouldRenderSurfaceFrame(2_000_001L, 1_000_000L, 2_000_000L, false))
        assertEquals(false, shouldRenderSurfaceFrame(1_500_000L, 1_000_000L, 2_000_000L, true))
        assertEquals(false, shouldRenderSurfaceFrame(2_000_000L, 1_000_000L, 2_000_000L, false, true))
        assertEquals(true, shouldRenderSurfaceFrame(2_000_000L, 1_000_000L, 2_000_000L, false, false))
    }
    @Test
    fun emptyNonEosOutputIsNotCountedAsAFrameRequest() {
        assertEquals(false, shouldRenderSurfaceFrame(1_500_000L, 1_000_000L, 2_000_000L, false, true))
    }

}