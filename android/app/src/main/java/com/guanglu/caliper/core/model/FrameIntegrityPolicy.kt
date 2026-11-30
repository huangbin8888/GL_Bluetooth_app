package com.guanglu.caliper.core.model

/**
 * 帧完整性判定：集中处理「合法短值」与「截尾帧」的边界，避免把半帧读数落库。
 *
 * 协议字面量仍集中在 GuangluCaliperHandler；本策略只负责结构性完整性，不改变解析结果。
 *
 * @author AI-Generated
 */
object FrameIntegrityPolicy {

    private val DATA_FRAME = Regex("^(DAT0|DAT1):([mi])([+-])(\\d+)(?:\\.(\\d+))?$")
    private val ACK_FRAME = Regex("^(MEAS|CLR|MOD|NAM):(OK|ERR)$")
    private val NAME_FRAME = Regex("^NAM:(?!OK$|ERR$).+$")
    private val FRAME_HEADER = Regex("^(DAT0|DAT1|MEAS|CLR|MOD|NAM):")

    /**
     * 完整帧：ACK / 名称回包按协议字面量匹配；数值帧必须具备小数部分。
     * DAT:m+15 这类无小数且整数位很短的帧在分片场景下极可能是截尾值，不予入库。
     */
    fun isCompleteFrame(text: String): Boolean {
        val frame = text.trim()
        if (frame.isEmpty()) return false
        if (ACK_FRAME.matches(frame) || NAME_FRAME.matches(frame)) return true
        val data = DATA_FRAME.matchEntire(frame) ?: return false
        return data.groupValues[5].isNotEmpty()
    }

    /** 可疑截尾帧：具备协议帧头但不能确认为完整帧，只能记诊断，不能进入 handle。 */
    fun isSuspiciousTail(text: String): Boolean {
        val frame = text.trim()
        if (frame.isEmpty() || isCompleteFrame(frame)) return false
        return FRAME_HEADER.containsMatchIn(frame)
    }
}
