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
 * Uses cached reflection so standard Android builds compile without proprietary ROM stubs
 * while natively unlocking Xiaomi X-axis linear motor frequency/curve modulation on HyperOS/MIUI.
 */
@Singleton
class MiHapticEngine @Inject constructor() {
    private enum class StartSignature {
        ATOMIC_EFFECT,
        LOOP_INTERVAL_AMPLITUDE,
        LOOP_ONLY,
        NO_ARGS,
        LOOP_INTERVAL_AMPLITUDE_FREQ,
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

    fun playHeJson(heJson: String): Boolean {
        val currentHandle = handle ?: return false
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
                        currentHandle.startMethod.invoke(player, 1, 0, 255)
                    StartSignature.LOOP_ONLY ->
                        currentHandle.startMethod.invoke(player, 1)
                    StartSignature.NO_ARGS ->
                        currentHandle.startMethod.invoke(player)
                    StartSignature.LOOP_INTERVAL_AMPLITUDE_FREQ ->
                        currentHandle.startMethod.invoke(player, 1, 0, 255, 0)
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
            val (startMethod, signature) = resolveStartMethod(playerClass, effectClass, defaultCtor != null)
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
    ): Pair<Method, StartSignature>? {
        if (hasDefaultConstructor) {
            runCatching {
                playerClass.getMethod("start", effectClass)
            }.getOrNull()?.let { return it to StartSignature.ATOMIC_EFFECT }
        }

        runCatching {
            playerClass.getMethod("start", Int::class.java, Int::class.java, Int::class.java)
        }.getOrNull()?.let { return it to StartSignature.LOOP_INTERVAL_AMPLITUDE }

        runCatching {
            playerClass.getMethod("start", Int::class.java)
        }.getOrNull()?.let { return it to StartSignature.LOOP_ONLY }

        runCatching {
            playerClass.getMethod("start")
        }.getOrNull()?.let { return it to StartSignature.NO_ARGS }

        runCatching {
            playerClass.getMethod(
                "start",
                Int::class.java,
                Int::class.java,
                Int::class.java,
                Int::class.java,
            )
        }.getOrNull()?.let { return it to StartSignature.LOOP_INTERVAL_AMPLITUDE_FREQ }

        return null
    }

    private companion object {
        const val TAG = "MiHapticEngine"
    }
}
