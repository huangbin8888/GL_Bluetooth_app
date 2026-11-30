package com.guanglu.caliper

import com.guanglu.caliper.core.model.FrameIntegrityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 截尾帧判定表驱动：完整帧才允许入库，可疑尾帧只记诊断。
 *
 * @author AI-Generated
 */
class FrameIntegrityPolicyTest {

    @Test fun complete_frames_are_accepted() {
        listOf(
            "DAT0:m+155.15",
            "DAT1:i-1.2485",
            "MEAS:OK",
            "MOD:ERR",
            "NAM:GL-BLE#0187"
        ).forEach { text ->
            assertTrue("应判为完整帧：$text", FrameIntegrityPolicy.isCompleteFrame(text))
            assertFalse("完整帧不应判为截尾：$text", FrameIntegrityPolicy.isSuspiciousTail(text))
        }
    }

    @Test fun truncated_frames_are_suspicious() {
        listOf(
            "DAT0:m+15",       // 分片后的短值，不能落库为 15mm
            "DAT0:m+155.",
            "DAT0:m+",
            "DAT1:",
            "MEAS:",
            "NAM:"
        ).forEach { text ->
            assertFalse("截尾帧不能判为完整：$text", FrameIntegrityPolicy.isCompleteFrame(text))
            assertTrue("应判为可疑截尾：$text", FrameIntegrityPolicy.isSuspiciousTail(text))
        }
    }

    @Test fun unrelated_noise_is_neither_complete_nor_suspicious() {
        listOf("", "  ", "random", "\u0000noise").forEach { text ->
            assertFalse(FrameIntegrityPolicy.isCompleteFrame(text))
            assertFalse(FrameIntegrityPolicy.isSuspiciousTail(text))
        }
        assertEquals(
            listOf("DAT0:m+15", "DAT1:"),
            listOf("DAT0:m+15", "DAT1:").filter(FrameIntegrityPolicy::isSuspiciousTail)
        )
    }
}
