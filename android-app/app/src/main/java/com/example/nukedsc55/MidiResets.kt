package com.example.nukedsc55

/**
 * MidiResets.kt — MIDI 파일 재생(곡 시작)용 리셋 메시지와 정책 스위치.
 *
 * MIDI 파일 플레이어는 곡을 바꿀 때마다 장치를 "곡 시작 전 상태"로 되돌려야 한다. 그렇지 않으면
 * 초기 설정(프로그램/팬/센드/SysEx)을 아예 보내지 않는 파일이 이전 곡의 설정을 그대로 이어받는다.
 * 엔진마다 쓰는 방법이 달라서 IEngine.resetForSong()이 엔진 고유 방식으로 처리하고,
 * 여기에는 그때 쓰는 상수만 둔다.
 */
object MidiResets {
    /** 완전 리셋 뒤 장치가 돌아올 때까지 기다리는 시간(ms). 실기/LCD로 확인해 조정할 것. */
    const val SETTLE_MS = 150L

    /** MT-32/CM 계열은 리셋 뒤 복귀가 더 오래 걸린다(88emu 문서: "takes a moment to come back"). */
    const val SETTLE_MT32_MS = 600L

    /**
     * SC-55(Nuked) 경로에서 곡 시작 때 GS Reset을 보낼지.
     * 이 경로에서는 "자동/전환 시점의 GS Reset 금지"가 확정되어 있다(리버브 과다 + stuck note 재현,
     * 세 차례 시도 후 폐기). 그 시도들은 리셋 직후 대기 없이 이어서 메시지를 보냈을 가능성이 있어서,
     * 대기(SETTLE_MS)를 둔 지금은 달라졌는지 시험해볼 수 있게 스위치로만 남긴다.
     * 기본 false = 기존 정책 유지(채널 기본값 복구만 수행).
     */
    const val FULL_RESET_SC55 = false

    /** 88emu의 Sound Canvas 계열(SC-55~SC-8850)에서 곡 시작 때 GS Reset을 보낼지. 위와 같은 이유로 기본 false. */
    const val FULL_RESET_88EMU_SOUND_CANVAS = false

    /** GM System On: F0 7E 7F 09 01 F7 */
    val GM_SYSTEM_ON = byteArrayOf(0xF0.toByte(), 0x7E, 0x7F, 0x09, 0x01, 0xF7.toByte())

    /** GS Reset: F0 41 10 42 12 40 00 7F 00 41 F7 (체크섬 0x41) */
    val GS_RESET = byteArrayOf(
        0xF0.toByte(), 0x41, 0x10, 0x42, 0x12, 0x40, 0x00, 0x7F, 0x00, 0x41, 0xF7.toByte()
    )

    /** XG System On: F0 43 10 4C 00 00 7E 00 F7 */
    val XG_SYSTEM_ON = byteArrayOf(
        0xF0.toByte(), 0x43, 0x10, 0x4C, 0x00, 0x00, 0x7E, 0x00, 0xF7.toByte()
    )
}
