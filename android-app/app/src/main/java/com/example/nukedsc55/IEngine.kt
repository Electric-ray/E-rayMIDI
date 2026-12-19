package com.example.nukedsc55

/**
 * 엔진 공용 LED 패널 데이터. MuntEngine이 munt-android 원본 GUI를 재현하며
 * 처음 만든 형태를 SoundFontEngine/SYXG50Engine도 그대로 재사용한다.
 * states: 비트 i = 채널(파트) i가 지금 소리를 내고 있는지 여부.
 * names : 채널별 표시 텍스트(악기명 또는 뱅크/프로그램 번호).
 */
data class PartInfo(val states: Long, val names: List<String>)

/**
 * IEngine — SC55Engine / MuntEngine / SoundFontEngine이 공유하는 공통 계약.
 *
 * (통합작업순서.md Phase 1 참고)
 *
 * 설계 메모: 초기화(initEngine)는 엔진마다 필요한 리소스가 근본적으로 달라서
 * (SC55Engine은 ROM 폴더 하나, MuntEngine은 MT-32 ROM 2개, SoundFontEngine은
 * .sf2 파일 경로 하나) 이 인터페이스에 억지로 통일된 init() 시그니처를 넣지
 * 않았다. 각 엔진은 자신만의 init 함수(initEngine(model), initEngine(sf2Path)
 * 등)로 리소스를 준비한 뒤, MainActivity는 그 다음부터는 IEngine 참조 하나로
 * 재생/정지/엔진 전환을 동일하게 다룬다.
 *
 * RtpMidiSession / UsbMidiManager는 완전히 엔진 독립적(콜백 기반)이라 세 엔진
 * 모두 동일한 인스턴스를 그대로 재사용한다 — 이 인터페이스는 그 재사용 구조를
 * 바꾸지 않고, 단지 MainActivity 쪽 엔진 스위칭 코드를 다형적으로 만든다.
 */
interface IEngine {

    /** 상태 메시지 콜백 (UI 표시용) */
    var onStatus: ((String) -> Unit)?

    /** 엔진이 현재 초기화되어 재생 가능한 상태인지 */
    val engineRunning: Boolean

    /** 이 엔진의 실제 네이티브 오디오 출력 레이트(Hz).
     *  SC-55: 66207Hz 고정 (리샘플링 금지 — 절대 하드코딩 32000Hz로 되돌리지 않기)
     *  munt : 32000Hz 고정
     *  SoundFont: 디바이스가 부여한 값 그대로(고정 레이트 제약 없음) */
    fun getNativeSampleRate(): Int

    // ── MIDI 입력 경로 (RTP-MIDI / USB-Serial) ──────────────────────────
    // 엔진 전환 시 반드시 이전 엔진의 stop()을 먼저 호출한 뒤 다음 엔진의
    // startRtp()/startUsb()를 호출할 것 — 두 엔진이 동시에 같은 네트워크/USB
    // 리소스를 잡으면 충돌한다.
    fun startRtp()
    fun stopRtp()
    fun startUsb(): Boolean
    fun stopUsb()

    /** 원시 MIDI 바이트 수신 (RtpMidiSession/UsbMidiManager 콜백에서 호출) */
    fun dispatchMidi(bytes: ByteArray)

    /** stuck note 방지용 강제 All Notes Off / All Sound Off */
    fun allNotesOff()

    /**
     * 엔진 리셋.
     * hard=true → 엔진 내부 상태를 완전히 초기 패치 상태로 되돌림
     *   (munt: MT-32 Master Reset SysEx 재생)
     *   (SC-55: 절대 자동 GS Reset을 걸지 않기로 확정됨 — SC55Engine 구현체는
     *    이 플래그와 무관하게 All Notes/Sound Off만 수행하고 GS Reset은
     *    사용자가 명시적으로 누르는 수동 리셋 버튼 경로에서만 별도 처리한다.
     *    자동 전환 로직에서 이 함수에 hard=true를 넘기더라도 SC55Engine은
     *    GS Reset을 걸지 않는다 — 정책 위반 방지용 안전장치.)
     */
    fun resetEngine(hard: Boolean)

    /**
     * MIDI 파일 플레이어가 곡을 처음부터 시작하기 직전에 호출한다: 장치를 "곡 시작 전 상태"로 되돌린다.
     * 이전 곡이 바꿔 둔 설정(프로그램/팬/센드/SysEx로 바꾼 파라미터)이 초기 설정을 보내지 않는 다음 곡에
     * 새어 들어가는 것을 막기 위한 것이다. 라이브 입력(RTP-MIDI/USB)에서는 호출되지 않는다.
     *
     * 반환값 = 장치가 돌아올 때까지 플레이어가 기다려야 하는 시간(ms).
     *   0 → 완전 리셋을 보내지 않았다(플레이어가 채널 기본값 복구만 수행).
     *   >0 → 엔진 고유 방식의 완전 리셋을 보냈다(플레이어는 그 시간 뒤에 곡을 시작).
     * 기본 구현은 GM System On이다(SoundFont처럼 GM 외 모드가 없는 엔진용).
     */
    fun resetForSong(): Long {
        dispatchMidi(MidiResets.GM_SYSTEM_ON)
        return MidiResets.SETTLE_MS
    }

    /**
     * true면 "유실 없는 입력원"(MIDI 파일 재생)으로 MIDI를 받는 중이라는 뜻.
     * RTP-MIDI(UDP)와 달리 Note Off/CC64가 유실되지 않으므로, 유실 대비용 노트 워치독(8초)/서스테인
     * 워치독(10초)과 "같은 음 재발음 시 강제 Note Off" 보정을 건너뛴다. 안 그러면 8초 넘게 지속되는
     * 음(오르간/스트링 등)이 곡 도중에 끊긴다. 워치독이 없는 엔진(MuntEngine)은 기본 구현(무시)을 그대로 쓴다.
     */
    var bypassWatchdogs: Boolean
        get() = false
        @Suppress("UNUSED_PARAMETER")
        set(value) {}

    /**
     * 오디오 출력 스트림만 다시 연다 (엔진 상태/소리 설정은 그대로).
     * 블루투스 통화가 끝나 A2DP로 돌아오거나 이어폰을 뽑고 꽂는 등 출력 경로가 바뀌면 AAudio 스트림이
     * 끊기는데, 네이티브 쪽이 대부분 스스로 복구하지만(AAudioRecover) 오디오 포커스를 되찾은 시점에 한 번 더
     * 확실히 하기 위해 쓴다. 지원하지 않는 엔진은 기본 구현(무시)을 쓴다.
     */
    fun restartAudio() {}

    /** 엔진 완전 종료 (RTP/USB 정지 + 네이티브 리소스 해제) */
    fun stop()
}
