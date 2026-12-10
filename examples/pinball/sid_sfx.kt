package demo.pinball

import c64.sid.*

const val SFX_FLIPPER: ubyte = 1
const val SFX_BUMPER: ubyte = 2
const val SFX_SLING: ubyte = 3
const val SFX_TARGET: ubyte = 4
const val SFX_ROLLOVER: ubyte = 5
const val SFX_PLUNGER: ubyte = 6
const val SFX_SPINNER: ubyte = 7
const val SFX_TILT: ubyte = 8
const val SFX_DRAIN: ubyte = 9

// 8-byte SFX patch table for SFX_FLIPPER(1)..SFX_DRAIN(9):
// [voice(0..2), freqHi, freqLo, delta(+128, scaled x4), timer, wave, ad, sr]
@section(".rodata") const val SFX_TABLE: ubyte[72] = [
    1, 0x12, 0x00,  68,  4, Waveform.NOISE,    0x03, 0x12, // 1: FLIPPER (delta -240 -> 128-60=68)
    0, 0x18, 0x00,  73,  8, Waveform.PULSE,    0x06, 0x24, // 2: BUMPER  (delta -220 -> 128-55=73)
    0, 0x0e, 0x00, 193,  6, Waveform.SAWTOOTH, 0x04, 0x33, // 3: SLING   (delta +260 -> 128+65=193)
    2, 0x22, 0x00, 168,  7, Waveform.PULSE,    0x05, 0x43, // 4: TARGET  (delta +160 -> 128+40=168)
    2, 0x30, 0x00, 150,  6, Waveform.TRIANGLE, 0x06, 0x45, // 5: ROLLOVER(delta +88  -> 128+22=150)
    1, 0x08, 0x00, 173, 10, Waveform.NOISE,    0x17, 0x24, // 6: PLUNGER (delta +180 -> 128+45=173)
    2, 0x42, 0x00,  53,  2, Waveform.TRIANGLE, 0x01, 0x01, // 7: SPINNER (delta -300 -> 128-75=53)
    2, 0x04, 0x00, 125, 24, Waveform.SAWTOOTH, 0x0a, 0x86, // 8: TILT    (delta -12  -> 128-3=125)
    2, 0x16, 0x00, 104, 18, Waveform.SAWTOOTH, 0x08, 0x65  // 9: DRAIN   (delta -96  -> 128-24=104)
]

var sfxMuted: bool = false
var pendingSfx: ubyte = 0

var vTimer: ubyte[3]
var vFreq: uword[3]
var vDelta: word[3]
var vWave: ubyte[3]

fun initSid() {
    vTimer[0] = 0
    vTimer[1] = 0
    vTimer[2] = 0
    voice1Control = 0
    voice2Control = 0
    voice3Control = 0
    voice1PulseWidthLow = 0x00
    voice1PulseWidthHigh = 0x06
    voice3PulseWidthLow = 0x00
    voice3PulseWidthHigh = 0x04
    filterResonanceRouting = 0
    filterCutoffLow = 0
    filterCutoffHigh = 0
    sfxMuted = false
    pendingSfx = 0
    filterModeVolume = Volume.MAX
}

fun toggleSfxMute() {
    sfxMuted = !sfxMuted
    filterModeVolume = if (sfxMuted) Volume.SILENT else Volume.MAX
}

fun playSfx(sfxId: ubyte) {
    if (!sfxMuted) pendingSfx = sfxId
}

fun writeSidVoice(v: ubyte, freq: uword, ctrl: ubyte, ad: ubyte, sr: ubyte, setEnv: bool) {
    if (v == 0) {
        voice1FrequencyLow = freq.lo
        voice1FrequencyHigh = freq.hi
        if (setEnv) {
            voice1AttackDecay = ad
            voice1SustainRelease = sr
        }
        voice1Control = ctrl
    } else if (v == 1) {
        voice2FrequencyLow = freq.lo
        voice2FrequencyHigh = freq.hi
        if (setEnv) {
            voice2AttackDecay = ad
            voice2SustainRelease = sr
        }
        voice2Control = ctrl
    } else {
        voice3FrequencyLow = freq.lo
        voice3FrequencyHigh = freq.hi
        if (setEnv) {
            voice3AttackDecay = ad
            voice3SustainRelease = sr
        }
        voice3Control = ctrl
    }
}

fun dispatchPendingSfx(sfxId: ubyte) {
    if (sfxMuted || sfxId == 0 || sfxId > 9) return
    val p: ubyte = (sfxId - 1) shl 3
    val v: ubyte = SFX_TABLE[p]
    val freq: uword = (SFX_TABLE[p + 1].toUword() shl 8) | SFX_TABLE[p + 2].toUword()
    val delta: word = (SFX_TABLE[p + 3].toWord() - 128) * 4
    val tim: ubyte = SFX_TABLE[p + 4]
    val wave: ubyte = SFX_TABLE[p + 5]
    val ad: ubyte = SFX_TABLE[p + 6]
    val sr: ubyte = SFX_TABLE[p + 7]

    vFreq[v] = freq
    vDelta[v] = delta
    vTimer[v] = tim
    vWave[v] = wave
    writeSidVoice(v, freq, wave | VoiceControl.GATE, ad, sr, true)
}

fun stepSidSfx() {
    if (pendingSfx != 0) {
        val s: ubyte = pendingSfx
        pendingSfx = 0
        dispatchPendingSfx(s)
    }
    var v: ubyte = 0
    while (v < 3) {
        if (vTimer[v] > 0) {
            vTimer[v] = vTimer[v] - 1
            val nf: word = vFreq[v].toWord() + vDelta[v]
            if (nf > 0x0100) vFreq[v] = nf.toUword()
            val ctrl: ubyte = if (vTimer[v] == 0) vWave[v] else (vWave[v] | VoiceControl.GATE)
            writeSidVoice(v, vFreq[v], ctrl, 0, 0, false)
        }
        v = v + 1
    }
}
