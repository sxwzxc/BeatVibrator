package com.lebaillyapp.beatvibrator.data.service

import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runtime bridge to Xiaomi's official MiHaptic framework APIs
 * (`android.os.DynamicEffect` and `android.os.HapticPlayer`, HE 1.0 JSON format).
 *
 * Prioritizes `start(int times, int interval, int amplitude)` so hardware overall DAC gain
 * (`1..255`) is dynamically modulated per beat alongside HE JSON `Intensity`.
 */
@Singleton
class MiHapticEngine @Inject constructor() {
    private enum class StartSignature {
        LOOP_INTERVAL_AMPLITUDE,
        LOOP_INTERVAL_AMPLITUDE_FREQ,
        ATOMIC_EFFECT,
        LOOP_ONLY,
        NO_ARGS,
    }

    private data class ReflectionHandle(
        val createEffect: Method,
        val defaultConstructor: Constructor<*>?,
        val effectConstructor: Constructor<*>?,
        val startMethod: Method,
        val startSignature: StartSignature,
        val stopMethod: Method?,
    )

    private val handle: ReflectionHandle? = probeHandle()
    private var reusablePlayer: Any? = null
    private var activePlayer: Any? = null

    val available: Boolean
        get() = handle != null

    /**
     * Plays a MiHaptic HE 1.0 JSON payload with explicit hardware gain [amplitude255] (`1..255`).
     */
    fun playHeJson(heJson: String, amplitude255: Int = 255): Boolean {
        val currentHandle = handle ?: return false
        val clampedAmp = amplitude255.coerceIn(1, 255)
        return try {
            val dynamicEffect = currentHandle.createEffect.invoke(null, heJson) ?: return false
            if (currentHandle.startSignature == StartSignature.ATOMIC_EFFECT && currentHandle.defaultConstructor != null) {
                val player = reusablePlayer ?: currentHandle.defaultConstructor.newInstance().also {
                    reusablePlayer = it
                }
                currentHandle.startMethod.invoke(player, dynamicEffect)
                activePlayer = player
                true
            } else {
                stop()
                val ctor = currentHandle.effectConstructor ?: return false
                val player = ctor.newInstance(dynamicEffect) ?: return false
                when (currentHandle.startSignature) {
                    StartSignature.LOOP_INTERVAL_AMPLITUDE ->
                        currentHandle.startMethod.invoke(player, 1, 0, clampedAmp)
                    StartSignature.LOOP_INTERVAL_AMPLITUDE_FREQ ->
                        currentHandle.startMethod.invoke(player, 1, 0, clampedAmp, 0)
                    StartSignature.LOOP_ONLY ->
                        currentHandle.startMethod.invoke(player, 1)
                    StartSignature.NO_ARGS ->
                        currentHandle.startMethod.invoke(player)
                    StartSignature.ATOMIC_EFFECT -> return false
                }
                activePlayer = player
                true
            }
        } catch (error: Throwable) {
            Log.w(TAG, "MiHaptic HE playback failed: ${error.javaClass.simpleName}")
            activePlayer = null
            reusablePlayer = null
            false
        }
    }

    fun stop() {
        val currentPlayer = activePlayer ?: return
        activePlayer = null
        val stopMethod = handle?.stopMethod ?: return
        try {
            stopMethod.invoke(currentPlayer)
        } catch (_: Throwable) {
            // Ignore stop failures when the ROM has already finished the haptic pattern.
        }
    }

    private fun probeHandle(): ReflectionHandle? = try {
        val effectClass = Class.forName("android.os.DynamicEffect")
        val playerClass = Class.forName("android.os.HapticPlayer")

        val isAvailableMethod = runCatching { playerClass.getMethod("isAvailable") }.getOrNull()
        val isSupported = (isAvailableMethod?.invoke(null) as? Boolean) ?: true
        if (!isSupported) {
            null
        } else {
            val createEffect = effectClass.getMethod("create", String::class.java)
            val defaultCtor = runCatching { playerClass.getConstructor() }.getOrNull()
            val effectCtor = runCatching { playerClass.getConstructor(effectClass) }.getOrNull()
            val (startMethod, signature) = resolveStartMethod(playerClass, effectClass, defaultCtor != null, effectCtor != null)
                ?: return null
            val stopMethod = runCatching { playerClass.getMethod("stop") }.getOrNull()
            ReflectionHandle(
                createEffect = createEffect,
                defaultConstructor = defaultCtor,
                effectConstructor = effectCtor,
                startMethod = startMethod,
                startSignature = signature,
                stopMethod = stopMethod,
            )
        }
    } catch (_: Throwable) {
        null
    }

    private fun resolveStartMethod(
        playerClass: Class<*>,
        effectClass: Class<*>,
        hasDefaultConstructor: Boolean,
        hasEffectConstructor: Boolean,
    ): Pair<Method, StartSignature>? {
        // Prefer overloads that accept explicit hardware amplitude (1..255) for real gentle-vs-strong contrast.
        if (hasEffectConstructor) {
            runCatching {
                playerClass.getMethod("start", Int::class.java, Int::class.java, Int::class.java)
            }.getOrNull()?.let { return it to StartSignature.LOOP_INTERVAL_AMPLITUDE }

            runCatching {
                playerClass.getMethod(
                    "start",
                    Int::class.java,
                    Int::class.java,
                    Int::class.java,
                    Int::class.java,
                )
            }.getOrNull()?.let { return it to StartSignature.LOOP_INTERVAL_AMPLITUDE_FREQ }
        }

        if (hasDefaultConstructor) {
            runCatching {
                playerClass.getMethod("start", effectClass)
            }.getOrNull()?.let { return it to StartSignature.ATOMIC_EFFECT }
        }

        if (hasEffectConstructor) {
            runCatching {
                playerClass.getMethod("start", Int::class.java)
            }.getOrNull()?.let { return it to StartSignature.LOOP_ONLY }

            runCatching {
                playerClass.getMethod("start")
            }.getOrNull()?.let { return it to StartSignature.NO_ARGS }
        }

        return null
    }

    private companion object {
        const val TAG = "MiHapticEngine"
    }
}
