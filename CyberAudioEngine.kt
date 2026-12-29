package com.example.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.example.data.model.AbilityKind
import com.example.data.model.AbilitySlot
import com.example.data.model.LobbyMusicTrack
import com.example.data.model.WeaponCategory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * Procedural audio & lobby synthesizer for CYBERCLUB V3.0.
 * Features original royalty-free synthesized lobby loops (Cyberpunk, Electronic, Ambient),
 * independent Master / Music / SFX volume mixing, and distinct UI/shop/reward/ability SFX.
 */
class CyberAudioEngine {
    private val sampleRate = 22050
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var musicThread: Thread? = null
    private val musicRunning = AtomicBoolean(false)

    @Volatile var enabled: Boolean = true
    @Volatile var masterVolume: Float = 0.85f
    @Volatile var musicVolume: Float = 0.48f
    @Volatile var sfxVolume: Float = 0.90f
    @Volatile var currentTrack: LobbyMusicTrack = LobbyMusicTrack.CYBERPUNK

    private val pistolPcm = loadWav("pistol") ?: synthLaserShot(durationMs = 95, startFreq = 920f, endFreq = 180f, noiseMix = 0.25f)
    private val smgPcm = loadWav("smg") ?: synthLaserShot(durationMs = 68, startFreq = 1150f, endFreq = 260f, noiseMix = 0.32f)
    private val arPcm = loadWav("rifle") ?: synthLaserShot(durationMs = 110, startFreq = 760f, endFreq = 130f, noiseMix = 0.38f)
    private val shotgunPcm = loadWav("shotgun") ?: synthLaserShot(durationMs = 180, startFreq = 320f, endFreq = 65f, noiseMix = 0.65f)
    private val sniperPcm = loadWav("sniper") ?: synthLaserShot(durationMs = 240, startFreq = 1480f, endFreq = 88f, noiseMix = 0.45f)
    private val specialPcm = loadWav("special") ?: synthLaserShot(durationMs = 190, startFreq = 1180f, endFreq = 420f, noiseMix = 0.22f)
    private val hitPcm = loadWav("hit") ?: synthTone(durationMs = 55, startFreq = 1650f, endFreq = 2100f, gain = 0.35f)
    private val headshotCritPcm = loadWav("crit") ?: synthChord(listOf(1860f, 2480f, 3120f), 95)
    private val reloadPcm = loadWav("reload") ?: synthDoubleClick()
    private val glooPcm = synthEnergySweep(durationMs = 260, startFreq = 220f, endFreq = 880f)
    private val abilityPcm = synthEnergySweep(durationMs = 310, startFreq = 340f, endFreq = 1320f)
    private val ultimatePcm = synthChord(listOf(196f, 293.66f, 440f, 587.33f), 460)
    private val uiClickPcm = synthTone(durationMs = 42, startFreq = 980f, endFreq = 1320f, gain = 0.22f)
    private val shopBuyPcm = synthChord(listOf(523.25f, 659.25f, 783.99f), 280)
    private val rewardClaimPcm = synthChord(listOf(587.33f, 739.99f, 880f, 1174.66f), 360)
    private val mailNotifyPcm = synthTone(durationMs = 110, startFreq = 780f, endFreq = 1040f, gain = 0.24f)
    private val victoryPcm = synthChord(listOf(523.25f, 659.25f, 783.99f, 1046.5f), 420)
    private val defeatPcm = synthChord(listOf(220.0f, 207.65f, 174.61f), 420)

    private val cyberpunkLoop: ShortArray by lazy { synthLobbyLoop(LobbyMusicTrack.CYBERPUNK) }
    private val electronicLoop: ShortArray by lazy { synthLobbyLoop(LobbyMusicTrack.ELECTRONIC) }
    private val ambientLoop: ShortArray by lazy { synthLobbyLoop(LobbyMusicTrack.AMBIENT) }

    fun applyConfig(enabled: Boolean, master: Float, music: Float, sfx: Float, track: LobbyMusicTrack) {
        this.enabled = enabled
        this.masterVolume = master.coerceIn(0f, 1f)
        this.musicVolume = music.coerceIn(0f, 1f)
        this.sfxVolume = sfx.coerceIn(0f, 1f)
        this.currentTrack = track
    }

    fun startLobbyMusic() {
        if (musicRunning.getAndSet(true)) return
        musicThread = Thread({
            var track: AudioTrack? = null
            var activeMode = currentTrack
            try {
                while (musicRunning.get()) {
                    if (!enabled || masterVolume <= 0.02f || musicVolume <= 0.02f) {
                        Thread.sleep(250L)
                        continue
                    }
                    activeMode = currentTrack
                    val loop = when (activeMode) {
                        LobbyMusicTrack.CYBERPUNK -> cyberpunkLoop
                        LobbyMusicTrack.ELECTRONIC -> electronicLoop
                        LobbyMusicTrack.AMBIENT -> ambientLoop
                    }
                    val vol = (masterVolume * musicVolume).coerceIn(0f, 1f)
                    val scaled = ShortArray(loop.size) { i ->
                        (loop[i] * vol).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_GAME)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(scaled.size * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()
                    track.write(scaled, 0, scaled.size)
                    track.play()
                    val sleepMs = (scaled.size * 1000L / sampleRate)
                    var elapsed = 0L
                    while (elapsed < sleepMs && musicRunning.get() && enabled && currentTrack == activeMode) {
                        Thread.sleep(150L)
                        elapsed += 150L
                    }
                    track.stop()
                    track.release()
                    track = null
                }
            } catch (_: Exception) {
                // Gracefully ignore audio hardware limitations
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {
                }
                musicRunning.set(false)
            }
        }, "CyberclubMusic").apply {
            isDaemon = true
            start()
        }
    }

    fun stopLobbyMusic() {
        musicRunning.set(false)
        musicThread?.interrupt()
        musicThread = null
    }

    fun playShot(category: WeaponCategory) {
        val pcm = when (category) {
            WeaponCategory.PISTOL -> pistolPcm
            WeaponCategory.SMG -> smgPcm
            WeaponCategory.ASSAULT_RIFLE -> arPcm
            WeaponCategory.SHOTGUN -> shotgunPcm
            WeaponCategory.SNIPER -> sniperPcm
            WeaponCategory.SPECIAL -> specialPcm
            WeaponCategory.MELEE -> meleePcm
            WeaponCategory.GRENADE -> explosionPcm
        }
        playBuffer(pcm)
    }

    private val meleePcm = loadWav("melee") ?: synthEnergySweep(durationMs = 120, startFreq = 920f, endFreq = 240f)
    private val explosionPcm = loadWav("explosion") ?: synthLaserShot(durationMs = 340, startFreq = 210f, endFreq = 38f, noiseMix = 0.82f)
    private val footstepPcm = loadWav("footstep") ?: synthLaserShot(durationMs = 45, startFreq = 180f, endFreq = 65f, noiseMix = 0.72f)

    fun playHit() = playBuffer(hitPcm)
    fun playHeadshotCrit() = playBuffer(headshotCritPcm)
    fun playReload() = playBuffer(reloadPcm)
    fun playGlooDeploy() = playBuffer(glooPcm)
    fun playAbility() = playBuffer(abilityPcm)
    fun playMeleeSwing() = playBuffer(meleePcm)
    fun playExplosion() = playBuffer(explosionPcm)
    fun playFootstep() = playBuffer(footstepPcm)
    fun playAbility(slot: AbilitySlot, kind: AbilityKind) {
        val pcm = when {
            slot == AbilitySlot.ULTIMATE -> ultimatePcm
            kind == AbilityKind.CAMOUFLAGE || kind == AbilityKind.SHORT_TELEPORT -> synthEnergySweep(200, 1100f, 380f)
            kind == AbilityKind.TOXIC_CLOUD || kind == AbilityKind.TOXIC_STORM -> synthEnergySweep(280, 260f, 520f)
            else -> abilityPcm
        }
        playBuffer(pcm)
    }
    fun playUiClick() = playBuffer(uiClickPcm)
    fun playShopBuy() = playBuffer(shopBuyPcm)
    fun playRewardClaim() = playBuffer(rewardClaimPcm)
    fun playMailNotify() = playBuffer(mailNotifyPcm)
    fun playVictory() = playBuffer(victoryPcm)
    fun playDefeat() = playBuffer(defeatPcm)

    private fun playBuffer(pcm: ShortArray) {
        val gain = (masterVolume * sfxVolume).coerceIn(0f, 1f)
        if (!enabled || gain <= 0.02f) return
        executor.execute {
            try {
                val scaled = if (gain >= 0.98f) pcm else ShortArray(pcm.size) { i ->
                    (pcm[i] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(scaled.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(scaled, 0, scaled.size)
                track.play()
                // Release later without blocking, so the next sound starts immediately.
                executor.schedule(
                    { releaseTrack(track) },
                    (scaled.size * 1000L / sampleRate) + 30L,
                    TimeUnit.MILLISECONDS
                )
            } catch (_: Exception) {
                // Ignore audio hardware failures on headless devices
            }
        }
    }

    private fun releaseTrack(track: AudioTrack) {
        try {
            track.stop()
            track.release()
        } catch (_: Exception) {
        }
    }

    /** Reads a 16-bit mono WAV from src/main/resources/sfx. Null if missing, so the synth is used. */
    private fun loadWav(name: String): ShortArray? = try {
        javaClass.getResourceAsStream("/sfx/$name.wav")?.use { stream ->
            val bytes = stream.readBytes()
            val data = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            ShortArray(data.remaining()).also { data.get(it) }
        }
    } catch (_: Exception) {
        null
    }

    private fun synthLobbyLoop(mode: LobbyMusicTrack): ShortArray {
        val durationSec = 4
        val count = sampleRate * durationSec
        val out = ShortArray(count)
        val bassNotes = when (mode) {
            LobbyMusicTrack.CYBERPUNK -> floatArrayOf(55f, 55f, 65.41f, 73.42f)
            LobbyMusicTrack.ELECTRONIC -> floatArrayOf(65.41f, 73.42f, 82.41f, 55f)
            LobbyMusicTrack.AMBIENT -> floatArrayOf(55f, 49f, 55f, 65.41f)
        }
        val arpNotes = when (mode) {
            LobbyMusicTrack.CYBERPUNK -> floatArrayOf(220f, 261.63f, 329.63f, 392f, 329.63f, 261.63f, 293.66f, 220f)
            LobbyMusicTrack.ELECTRONIC -> floatArrayOf(261.63f, 329.63f, 392f, 523.25f, 392f, 329.63f, 293.66f, 392f)
            LobbyMusicTrack.AMBIENT -> floatArrayOf(220f, 329.63f, 440f, 329.63f)
        }
        for (i in 0 until count) {
            val t = i.toFloat() / sampleRate
            val barIdx = ((t / 1.0f).toInt()) % bassNotes.size
            val bassF = bassNotes[barIdx]
            val stepPerSec = when (mode) {
                LobbyMusicTrack.CYBERPUNK -> 4
                LobbyMusicTrack.ELECTRONIC -> 6
                LobbyMusicTrack.AMBIENT -> 1
            }
            val arpIdx = ((t * stepPerSec).toInt()) % arpNotes.size
            val arpF = arpNotes[arpIdx]
            val stepFrac = (t * stepPerSec) % 1f
            val arpEnv = if (mode == LobbyMusicTrack.AMBIENT) 0.12f else exp(-3.8 * stepFrac).toFloat() * 0.14f
            val bass = sin(2.0 * PI * bassF * t).toFloat() * 0.18f +
                sin(4.0 * PI * bassF * t).toFloat() * (if (mode == LobbyMusicTrack.CYBERPUNK) 0.08f else 0.04f)
            val pad = sin(2.0 * PI * (bassF * 2f) * t).toFloat() * 0.07f
            val arp = sin(2.0 * PI * arpF * t).toFloat() * arpEnv
            val kickFrac = (t * 2f) % 1f
            val kick = if (mode == LobbyMusicTrack.AMBIENT) 0f else sin(2.0 * PI * (95f - kickFrac * 60f) * kickFrac).toFloat() * exp(-12.0 * kickFrac).toFloat() * 0.16f
            val sample = (bass + pad + arp + kick).coerceIn(-0.95f, 0.95f)
            out[i] = (sample * Short.MAX_VALUE * 0.72f).toInt().toShort()
        }
        return out
    }

    private fun synthLaserShot(durationMs: Int, startFreq: Float, endFreq: Float, noiseMix: Float): ShortArray {
        val count = (sampleRate * durationMs) / 1000
        val out = ShortArray(count)
        var phase = 0.0
        for (i in 0 until count) {
            val t = i.toFloat() / count
            val freq = startFreq + (endFreq - startFreq) * t * t
            phase += 2.0 * PI * freq / sampleRate
            val env = exp(-4.8 * t).toFloat()
            val tone = sin(phase).toFloat()
            val noise = (Random.nextFloat() * 2f - 1f)
            val s = ((1f - noiseMix) * tone + noiseMix * noise) * env * 0.45f
            out[i] = (s.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    private fun synthTone(durationMs: Int, startFreq: Float, endFreq: Float, gain: Float): ShortArray {
        val count = (sampleRate * durationMs) / 1000
        val out = ShortArray(count)
        var phase = 0.0
        for (i in 0 until count) {
            val t = i.toFloat() / count
            val freq = startFreq + (endFreq - startFreq) * t
            phase += 2.0 * PI * freq / sampleRate
            val env = (1f - t) * gain
            out[i] = ((sin(phase) * env).coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    private fun synthDoubleClick(): ShortArray {
        val count = (sampleRate * 160) / 1000
        val out = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toFloat() / count
            val burst = if (t < 0.25f || (t in 0.55f..0.8f)) 1f else 0f
            val env = burst * 0.28f
            val n = (Random.nextFloat() * 2f - 1f) * 0.5f + sin(2 * PI * 640 * i / sampleRate).toFloat() * 0.5f
            out[i] = (n * env * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    private fun synthEnergySweep(durationMs: Int, startFreq: Float, endFreq: Float): ShortArray {
        val count = (sampleRate * durationMs) / 1000
        val out = ShortArray(count)
        var phase = 0.0
        for (i in 0 until count) {
            val t = i.toFloat() / count
            val freq = startFreq + (endFreq - startFreq) * t
            phase += 2.0 * PI * freq / sampleRate
            val env = sin(PI * t).toFloat() * 0.36f
            out[i] = ((sin(phase) * 0.7 + sin(phase * 1.5) * 0.3) * env * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    private fun synthChord(freqs: List<Float>, durationMs: Int): ShortArray {
        val count = (sampleRate * durationMs) / 1000
        val out = ShortArray(count)
        for (i in 0 until count) {
            val t = i.toFloat() / count
            val env = (1f - t * 0.7f) * 0.22f
            var sum = 0.0
            for (f in freqs) sum += sin(2.0 * PI * f * i / sampleRate)
            val sample = (sum / freqs.size) * env
            out[i] = (sample.coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort()
        }
        return out
    }

    fun release() {
        stopLobbyMusic()
        executor.shutdownNow()
    }
}
