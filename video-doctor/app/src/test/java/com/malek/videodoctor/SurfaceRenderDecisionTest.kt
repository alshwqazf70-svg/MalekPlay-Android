package com.malek.videodoctor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceRenderDecisionTest {
    @Test fun rendersOnlyInsideRange() {
        assertFalse(shouldRenderSurfaceFrame(99, 100, 200, false))
        assertTrue(shouldRenderSurfaceFrame(100, 100, 200, false))
        assertTrue(shouldRenderSurfaceFrame(200, 100, 200, false))
        assertFalse(shouldRenderSurfaceFrame(201, 100, 200, false))
    }

    @Test fun codecConfigIsNotRendered() {
        assertFalse(shouldRenderSurfaceFrame(150, 100, 200, true))
    }

    @Test fun verdictDistinguishesCallbackOutcomes() {
        assertEquals("لم تصل إطارات ضمن النطاق إلى مرحلة طلب العرض.", surfaceRenderVerdict(0, 0))
        assertEquals("لم تصل أي إشارة اكتمال عرض من Surface رغم طلب عرض الإطارات؛ تحقق من توافق المفكك والجهاز.", surfaceRenderVerdict(10, 0))
        assertEquals("وصلت إشارات عرض لبعض الإطارات فقط؛ توجد فجوة بين طلبات العرض وإشعارات Surface أو أن بعض الإشعارات تأخرت.", surfaceRenderVerdict(10, 8))
        assertEquals("تطابق عدد إشعارات اكتمال العرض مع عدد طلبات العرض المسجلة.", surfaceRenderVerdict(10, 10))
        assertEquals("عدد إشعارات العرض تجاوز عدد طلبات العرض؛ توجد حالة عدم تطابق في العدّ ويجب عدم اعتبار الاختبار ناجحًا.", surfaceRenderVerdict(10, 11))
    }
}
