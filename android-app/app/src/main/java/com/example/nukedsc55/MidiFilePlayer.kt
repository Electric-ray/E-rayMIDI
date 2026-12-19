package com.example.nukedsc55

import java.util.concurrent.locks.LockSupport

/**
 * MidiFilePlayer.kt — 파싱된 MIDI 곡(MidiSequence) 한 곡을 재생하는 시퀀서.
 *
 * "MIDI 파일 재생"을 새 오디오 경로로 만들지 않고, RTP-MIDI/USB와 똑같은 "또 하나의 MIDI 입력원"으로
 * 취급한다: 정해진 시각이 되면 메시지를 IEngine.dispatchMidi()에 넣을 뿐이다. 그래서 모든 엔진이
 * 코드 수정 없이 파일을 재생할 수 있다.
 *
 * 안드로이드 API를 쓰지 않는다(스레드 우선순위는 threadInit으로 주입) → JVM에서 그대로 테스트 가능.
 *
 * 스레드 모델
 *  - 재생 중에는 전용 스레드 1개가 시각에 맞춰 메시지를 보낸다.
 *  - 일시정지/정지/시크/다른 곡 로드는 session 번호를 올려서 이전 스레드가 스스로 물러나게 한다.
 *    메시지 전송과 session 확인은 같은 lock 안에서 하므로, 정지 직후에 Note On이 새어 나가 음이 걸리는 일이 없다.
 *
 * 곡 시작 리셋
 *  곡을 처음부터(또는 정지 상태에서 시크해) 시작할 때마다 장치를 "곡 시작 전 상태"로 되돌린다. 안 그러면
 *  초기 설정(프로그램/팬/센드/SysEx)을 보내지 않는 파일이 이전 곡의 설정을 그대로 이어받는다.
 *   1) IEngine.resetForSong() — 엔진 고유의 완전 리셋. 보냈으면 MidiResets의 대기 시간만큼 기다린다.
 *   2) 대기 뒤 채널 기본값 복구(채널별로 간격을 두고 전송). 완전 리셋을 못 보낸 엔진은 프로그램/뱅크/팬/센드까지,
 *      보낸 엔진은 컨트롤러 초기화와 볼륨만.
 *   3) 시크로 시작한 경우 그 위치의 악기 상태 복구(chase).
 *  일시정지 후 이어 재생이나 재생 중 시크는 리셋하지 않는다(장치가 이미 이 곡의 상태이므로).
 *
 * 볼륨
 *  엔진 네이티브 게인은 Kotlin에서 접근할 수 없으므로, 파일 재생 볼륨은 채널 볼륨(CC7)에 마스터 비율을 곱하는
 *  방식으로 구현했다. 곡이 보내는 CC7은 가로채서 비율을 곱해 전달하고, 슬라이더를 움직이면 16채널에
 *  CC7을 다시 보낸다. (곡이 정한 값보다 키울 수는 없고 줄이기만 한다. 라이브 입력에는 영향 없음)
 */
class MidiFilePlayer(
    private val engineProvider: () -> IEngine?,
    private val threadInit: () -> Unit = {}
) {
    enum class State { STOPPED, PLAYING, PAUSED }

    companion object {
        private const val END_PAD_US = 1_000_000L   // 마지막 이벤트 뒤 잔향이 사라질 여유
        private const val MAX_PARK_NS = 20_000_000L // 대기 중에도 20ms마다 정지/일시정지 요청 확인
        private const val CHANNEL_GAP_NS = 2_000_000L // 채널 기본값 복구 시 채널 사이 간격(2ms) — MIDI 입력 버퍼 보호
        private const val DEFAULTS_LEAD_MS = 40L       // 채널 기본값 복구(16채널 x 2ms)가 끝날 때까지 곡 시작을 미루는 시간
        private const val DRUM_CH = 9                  // 0 기반 채널 10 — 뱅크 셀렉트를 보내면 XG 등에서 드럼 파트가 멜로딕이 됨
    }

    @Volatile var state: State = State.STOPPED
        private set

    /**
     * 재생/일시정지/정지 상태가 바뀔 때마다 호출 (자연 종료 포함). 어느 스레드에서든 불릴 수 있다.
     * 앱이 화면을 꺼도 MediaSession 재생 상태를 정확히 유지하는 데 쓴다 — UI 타이머에만 의존하면
     * 백그라운드에서 세션이 "정지"로 굳어, 블루투스 재생/일시정지 키가 반대로 해석되거나 무시된다.
     */
    @Volatile var onStateChanged: (() -> Unit)? = null

    /** 곡이 끝까지 자연스럽게 재생되었을 때만 호출 (정지/일시정지/다른 곡 전환에서는 호출 안 됨). 재생 스레드에서 호출됨. */
    @Volatile var onFinished: (() -> Unit)? = null

    private val lock = Any()
    @Volatile private var session = 0
    @Volatile private var startNano = 0L      // PLAYING 중: 곡 위치 0에 해당하는 System.nanoTime() 값
    private var pausedPosUs = 0L
    @Volatile private var seq: MidiSequence? = null
    private val chanVol = IntArray(16) { 100 } // 곡이 마지막으로 지정한 채널별 CC7 (GM 기본값 100)
    @Volatile private var master = 100          // 0..100 (%)

    /** true = 장치가 아직 "이 곡의 시작 전 상태"가 아니다 → 다음 재생 시작 때 리셋 (불러오기/정지/자연 종료 시 true). */
    private var resetPending = true

    val hasSequence: Boolean get() = seq != null
    val durationMs: Long get() = (seq?.durationUs ?: 0L) / 1000L
    val positionMs: Long get() = positionUs() / 1000L
    val volume: Int get() = master

    // ── 공개 API ─────────────────────────────────────────────────────────

    /** 곡을 불러온다 (재생 중이던 곡은 정지). 재생은 play()로 시작. */
    fun load(s: MidiSequence) {
        synchronized(lock) {
            if (state != State.STOPPED) haltLocked()
            seq = s
            pausedPosUs = 0L
            resetPending = true
        }
        onStateChanged?.invoke()
    }

    /** 정지 상태면 처음부터, 일시정지 상태면 그 자리부터 재생. */
    fun play() {
        synchronized(lock) {
            val s = seq ?: return
            when (state) {
                State.PLAYING -> {}
                State.PAUSED -> startWorkerLocked(s, pausedPosUs)
                State.STOPPED -> startWorkerLocked(s, 0L)   // 곡 시작 리셋은 startWorkerLocked가 수행
            }
        }
        onStateChanged?.invoke()
    }

    fun pause() {
        synchronized(lock) {
            if (state != State.PLAYING) return
            pausedPosUs = positionUs()
            session++
            state = State.PAUSED
            engineProvider()?.allNotesOff()
        }
        onStateChanged?.invoke()
    }

    fun stop() {
        synchronized(lock) { haltLocked() }
        onStateChanged?.invoke()
    }

    fun seekTo(posMs: Long) {
        synchronized(lock) {
            val s = seq ?: return
            val target = (posMs * 1000L).coerceIn(0L, s.durationUs)
            val wasPlaying = state == State.PLAYING
            session++
            pausedPosUs = target
            if (!resetPending) {
                // 장치가 이미 이 곡의 상태 → 지금 위치의 악기 상태를 바로 복구
                engineProvider()?.allNotesOff()
                chaseLocked(s, target)
            }
            // resetPending이면 장치가 아직 곡 시작 전 상태다. 리셋이 먼저 가야 하므로 복구는 재생을 시작할 때
            // (startWorkerLocked: 리셋 → 대기 → 기본값 → 복구) 한꺼번에 한다.
            if (wasPlaying) startWorkerLocked(s, target) else state = State.PAUSED
        }
        onStateChanged?.invoke()
    }

    /** 파일 재생 볼륨 0..100(%). */
    fun setVolume(percent: Int) {
        synchronized(lock) {
            master = percent.coerceIn(0, 100)
            if (state != State.STOPPED) {
                val e = engineProvider() ?: return
                for (ch in 0 until 16) e.dispatchMidi(cc7(ch))
            }
        }
    }

    // ── 내부 구현 ────────────────────────────────────────────────────────

    private fun positionUs(): Long {
        val s = seq ?: return 0L
        return when (state) {
            State.PLAYING -> ((System.nanoTime() - startNano) / 1000L).coerceIn(0L, s.durationUs)
            State.PAUSED -> pausedPosUs
            State.STOPPED -> 0L
        }
    }

    private fun haltLocked() {
        session++
        state = State.STOPPED
        pausedPosUs = 0L
        resetPending = true
        engineProvider()?.allNotesOff()
    }

    /**
     * 곡 시작 리셋 1단계(lock 안, 호출 스레드): 소리 정리 + 채널 볼륨 기본값 + 엔진 고유 완전 리셋.
     * 반환값 = 장치가 돌아올 때까지 기다릴 시간(ms), 0이면 완전 리셋을 보내지 않은 것.
     */
    private fun beginSongLocked(): Long {
        val e = engineProvider() ?: return 0L
        e.allNotesOff()
        for (ch in 0 until 16) chanVol[ch] = 100
        return e.resetForSong()
    }

    /**
     * 곡 시작 리셋 2단계(재생 스레드, 대기 뒤): 채널 기본값 복구. 채널마다 lock을 잡았다 놓으며 간격을 두고 보낸다
     * (정지 요청에 바로 반응하고, 한꺼번에 몰아 보내 장치의 MIDI 입력 버퍼가 넘치는 것도 피한다).
     * fullReset=true면 장치가 이미 리셋됐으므로 컨트롤러 초기화와 볼륨만, false면 프로그램/뱅크/팬/센드까지.
     * 세션이 바뀌어 중단되면 false.
     */
    private fun applyChannelDefaults(my: Int, fullReset: Boolean): Boolean {
        for (ch in 0 until 16) {
            synchronized(lock) {
                if (session != my) return false
                val e = engineProvider() ?: return true
                val st = 0xB0 or ch
                e.dispatchMidi(byteArrayOf(st.toByte(), 121, 0))                 // Reset All Controllers
                if (!fullReset) {
                    if (ch != DRUM_CH) {
                        e.dispatchMidi(byteArrayOf(st.toByte(), 0, 0))           // Bank Select MSB
                        e.dispatchMidi(byteArrayOf(st.toByte(), 32, 0))          // Bank Select LSB
                    }
                    e.dispatchMidi(byteArrayOf((0xC0 or ch).toByte(), 0))        // Program Change 0
                    e.dispatchMidi(byteArrayOf(st.toByte(), 10, 64))             // Pan 중앙
                    e.dispatchMidi(byteArrayOf(st.toByte(), 91, 40))             // Reverb Send (GM/GS/XG 기본값)
                    e.dispatchMidi(byteArrayOf(st.toByte(), 93, 0))              // Chorus Send
                }
                e.dispatchMidi(cc7(ch))
            }
            LockSupport.parkNanos(CHANNEL_GAP_NS)
        }
        return true
    }

    /** deadline(System.nanoTime 기준)까지 기다린다. 그 사이 세션이 바뀌면(정지/일시정지/시크/다른 곡) false. */
    private fun parkUntil(my: Int, deadline: Long): Boolean {
        while (true) {
            if (session != my) return false
            val wait = deadline - System.nanoTime()
            if (wait <= 0L) return true
            LockSupport.parkNanos(minOf(wait, MAX_PARK_NS))
        }
    }

    private fun startWorkerLocked(s: MidiSequence, posUs: Long) {
        session++
        val my = session
        pausedPosUs = posUs

        // 장치가 곡 시작 전 상태가 아니면(불러온 직후/정지 후/자연 종료 후) 여기서 리셋을 시작한다.
        // 일시정지에서 이어 재생하거나 재생 중 시크한 경우에는 리셋하지 않는다.
        val fresh = resetPending
        var settleMs = 0L
        if (fresh) {
            resetPending = false
            settleMs = beginSongLocked()
        }
        val fullReset = settleMs > 0L

        // 리셋 대기 + 채널 기본값 복구가 끝난 뒤에 곡 시간 0이 오도록 시작 시각을 미룬다.
        val leadNs = if (fresh) (settleMs + DEFAULTS_LEAD_MS) * 1_000_000L else 0L
        val t0 = System.nanoTime() + leadNs - posUs * 1000L
        startNano = t0
        state = State.PLAYING
        val startIdx = lowerBound(s.timesUs, posUs)
        Thread({
            threadInit()
            if (fresh) {
                if (!parkUntil(my, System.nanoTime() + settleMs * 1_000_000L)) return@Thread
                if (!applyChannelDefaults(my, fullReset)) return@Thread
                if (posUs > 0L) {
                    synchronized(lock) {
                        if (session != my) return@Thread
                        chaseLocked(s, posUs) // 정지 상태에서 시크한 경우: 리셋 뒤에 그 위치의 악기 상태를 복구
                    }
                }
            }
            runLoop(s, my, t0, startIdx)
        }, "MidiFilePlayer").apply { isDaemon = true; start() }
    }

    private fun runLoop(s: MidiSequence, my: Int, t0: Long, startIdx: Int) {
        val n = s.messages.size
        val times = s.timesUs
        val endUs = maxOf(s.durationUs, if (n > 0) times[n - 1] else 0L) + END_PAD_US
        var i = startIdx
        while (true) {
            if (session != my) return
            val target = t0 + (if (i < n) times[i] else endUs) * 1000L
            val wait = target - System.nanoTime()
            if (wait > 0L) {
                LockSupport.parkNanos(minOf(wait, MAX_PARK_NS))
                continue
            }
            if (i >= n) break
            synchronized(lock) {
                if (session != my) return
                sendLocked(s.messages[i])
            }
            i++
        }
        // 곡이 끝까지 재생됨
        val done = synchronized(lock) {
            if (session != my) false else { state = State.STOPPED; pausedPosUs = 0L; resetPending = true; true }
        }
        if (done) {
            engineProvider()?.allNotesOff() // 끝나지 않은 노트/서스테인 정리
            onStateChanged?.invoke()
            onFinished?.invoke()
        }
    }

    /** lock 안에서만 호출. 곡이 보내는 CC7은 가로채서 마스터 볼륨 비율을 곱해 전달한다. */
    private fun sendLocked(m: ByteArray) {
        val e = engineProvider() ?: return
        if (m.size == 3 && (m[0].toInt() and 0xF0) == 0xB0 && m[1].toInt() == 7) {
            val ch = m[0].toInt() and 0x0F
            chanVol[ch] = m[2].toInt() and 0x7F
            e.dispatchMidi(cc7(ch))
        } else {
            e.dispatchMidi(m)
        }
    }

    private fun cc7(ch: Int): ByteArray =
        byteArrayOf((0xB0 or ch).toByte(), 7, ((chanVol[ch] * master + 50) / 100).toByte())

    /**
     * 시크 후 재생 위치의 "악기 상태"를 복구한다: target 이전의 컨트롤러/프로그램/피치벤드/SysEx를
     * (노트는 제외하고) 다시 보낸다. 같은 컨트롤러가 여러 번 나오면 마지막 값만 보내고, 발생 순서는 유지한다.
     */
    private fun chaseLocked(s: MidiSequence, targetUs: Long) {
        val end = lowerBound(s.timesUs, targetUs)
        val latest = LinkedHashMap<Long, ByteArray>()
        var sysexId = 0L
        for (i in 0 until end) {
            val m = s.messages[i]
            val st = m[0].toInt() and 0xFF
            val hi = st and 0xF0
            when {
                st == 0xF0 -> { sysexId++; latest[-sysexId] = m }
                hi == 0xB0 && m.size >= 3 -> {
                    val key = (st.toLong() shl 8) or (m[1].toLong() and 0x7F)
                    latest.remove(key); latest[key] = m
                }
                hi == 0xC0 || hi == 0xE0 -> {
                    val key = (st.toLong() shl 8) or 0x80L
                    latest.remove(key); latest[key] = m
                }
            }
        }
        for (m in latest.values) sendLocked(m)
    }

    /** timesUs(오름차순)에서 key 이상인 첫 인덱스. */
    private fun lowerBound(a: LongArray, key: Long): Int {
        var lo = 0
        var hi = a.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < key) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
