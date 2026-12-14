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
        LOOP_INTERVAL_AMPLITUDE,
        LOOP_ONLY,
        NO_ARGS,
        LOOP_INTERVAL_AMPLITUDE_FREQ,
    }

    private data class ReflectionHandle(
        val createEffect: Method,
        val playerConstructor: Constructor<*>,
        val startMethod: Method,
        val startSignature: StartSignature,
        val stopMethod: Method?,
    )

    private val handle: ReflectionHandle? = probeHandle()
    private var activePlayer: Any? = null

    val available: Boolean
        get() = handle != null

    fun playHeJson(heJson: String): Boolean {
        val currentHandle = handle ?: return false
        return try {
            stop()
            val dynamicEffect = currentHandle.createEffect.invoke(null, heJson) ?: return false
            val player = currentHandle.playerConstructor.newInstance(dynamicEffect) ?: return false
            when (currentHandle.startSignature) {
                StartSignature.LOOP_INTERVAL_AMPLITUDE ->
                    currentHandle.startMethod.invoke(player, 1, 0, 255)
                StartSignature.LOOP_ONLY ->
                    currentHandle.startMethod.invoke(player, 1)
                StartSignature.NO_ARGS ->
                    currentHandle.startMethod.invoke(player)
                StartSignature.LOOP_INTERVAL_AMPLITUDE_FREQ ->
                    currentHandle.startMethod.invoke(player, 1, 0, 255, 0)
            }
            activePlayer = player
            true
        } catch (error: Throwable) {
            Log.w(TAG, "MiHaptic HE playback failed: ${error.javaClass.simpleName}")
            activePlayer = null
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
            val constructor = playerClass.getConstructor(effectClass)
            val (startMethod, signature) = resolveStartMethod(playerClass) ?: return null
            val stopMethod = runCatching { playerClass.getMethod("stop") }.getOrNull()
            ReflectionHandle(
                createEffect = createEffect,
                playerConstructor = constructor,
                startMethod = startMethod,
                startSignature = signature,
                stopMethod = stopMethod,
            )
        }
    } catch (_: Throwable) {
        null
    }

    private fun resolveStartMethod(playerClass: Class<*>): Pair<Method, StartSignature>? {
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
