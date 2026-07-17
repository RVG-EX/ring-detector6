package com.ringdetector

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.*
import kotlin.math.*

/**
 * 铃声检测引擎 — 实时监听麦克风，识别电话铃声特征
 *
 * 检测原理（双策略）：
 *   策略A（间歇模式）：以 8000Hz 采样率录制，每 128ms 做 FFT，
 *     分析 400~4000Hz 频带能量，检测"响→停→响→停"的周期性模式，
 *     适用于手机等间歇性铃声。
 *   策略B（持续模式）：检测持续 3 秒以上的连续高强度音频，
 *     适用于座机等持续型铃声。
 *   任一策略触发即视为检测到铃声。
 */
class RingDetector(
    private val onRingDetected: () -> Unit,
    private val onLevelUpdate: (Float) -> Unit,
    private val onWakeLockRefresh: (() -> Unit)? = null
) {
    companion object {
        const val SAMPLE_RATE = 8000
        private const val FFT_SIZE = 1024
        private const val CHUNK_MS = FFT_SIZE * 1000 / SAMPLE_RATE // 128ms

        // 扩展频带范围：覆盖座机（~425Hz）和手机铃声（400~4000Hz）
        private const val MIN_FREQ = 400f
        private const val MAX_FREQ = 4000f

        // 能量阈值（相对值，0~1），比原版稍灵敏
        private const val ENERGY_THRESHOLD = 0.22f

        // 连续音检测阈值
        private const val CONTINUOUS_THRESHOLD = 0.18f

        // 间歇模式参数（放宽，适应不同电话的振铃节奏）
        private const val RING_ON_MIN_CHUNKS = 4     // ~0.5s
        private const val RING_ON_MAX_CHUNKS = 24    // ~3.0s
        private const val RING_OFF_MIN_CHUNKS = 12   // ~1.5s
        private const val RING_OFF_MAX_CHUNKS = 40   // ~5.0s

        // 至少检测到 2 个完整响-停周期才触发
        private const val MIN_RING_CYCLES = 2

        // 连续音：持续超过约 3 秒视为座机持续铃声
        private const val CONTINUOUS_RING_CHUNKS = 24 // ~3秒

        // 基线采集长度（chunk 数），约 5 秒
        private const val BASELINE_CHUNKS = 40
    }

    private var audioRecord: AudioRecord? = null
    @Volatile var isRunning: Boolean = false
        private set
    private var job: Job? = null

    // 模式识别状态（策略A：间歇模式）
    private var ringCycleCount = 0
    private var consecutiveOnChunks = 0
    private var consecutiveOffChunks = 0
    private var patternState = 0 // 0=waiting, 1=ring_on, 2=ring_off

    // 连续音检测状态（策略B：持续模式）
    private var sustainedLoudChunks = 0

    // 自适应基线
    private val baselineCollector = mutableListOf<Float>()
    private var baselineSamples = 0
    private var peakEnergy = 1f

    // 唤醒锁刷新计时
    private var totalChunks = 0L

    /**
     * 开始监听
     */
    fun start(scope: CoroutineScope) {
        if (isRunning) return
        isRunning = true

        val bufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(FFT_SIZE * 2)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize
        )

        audioRecord?.startRecording()

        // 重置所有状态
        baselineCollector.clear()
        baselineSamples = 0
        peakEnergy = 1f
        resetPattern()
        sustainedLoudChunks = 0
        totalChunks = 0

        job = scope.launch(Dispatchers.IO) {
            val buffer = ShortArray(FFT_SIZE)
            while (isActive && isRunning) {
                val read = audioRecord?.read(buffer, 0, FFT_SIZE) ?: -1
                if (read <= 0) continue

                totalChunks++

                // 每 ~60 秒刷新一次唤醒锁（460 chunks × 128ms ≈ 59s）
                if (totalChunks % 460 == 0L) {
                    onWakeLockRefresh?.invoke()
                }

                // Short → Float，归一化到 [-1, 1]
                val samples = FloatArray(FFT_SIZE) { buffer[it].toFloat() / 32768f }

                // 汉宁窗：减少频谱泄漏
                for (i in samples.indices) {
                    samples[i] *= (0.5f - 0.5f * cos(2.0 * PI * i / (FFT_SIZE - 1))).toFloat()
                }

                // FFT
                val fft = FFT(FFT_SIZE)
                fft.forward(samples)

                // 计算各频带幅度谱
                val magnitudes = FloatArray(FFT_SIZE / 2)
                for (i in 0 until FFT_SIZE / 2) {
                    magnitudes[i] = sqrt(
                        fft.real[i] * fft.real[i] + fft.imag[i] * fft.imag[i]
                    ).toFloat()
                }

                // 目标频带能量（400~4000Hz）
                val minBin = (MIN_FREQ * FFT_SIZE / SAMPLE_RATE).toInt().coerceAtLeast(1)
                val maxBin = (MAX_FREQ * FFT_SIZE / SAMPLE_RATE).toInt()
                    .coerceAtMost(FFT_SIZE / 2 - 1)
                var bandEnergy = 0f
                for (i in minBin..maxBin) {
                    bandEnergy += magnitudes[i] * magnitudes[i]
                }
                bandEnergy /= (maxBin - minBin + 1)
                bandEnergy = sqrt(bandEnergy)

                // 全频带能量（跳过 DC，用于归一化）
                var totalEnergy = 0f
                for (i in 1 until FFT_SIZE / 2) {
                    totalEnergy += magnitudes[i] * magnitudes[i]
                }
                totalEnergy = sqrt(totalEnergy).coerceAtLeast(0.001f)

                // 归一化能量：目标频带在全频带中的占比
                val normalizedEnergy = bandEnergy / totalEnergy

                // ========== 自适应基线采集（前 ~5 秒） ==========
                if (baselineSamples < BASELINE_CHUNKS) {
                    baselineCollector.add(normalizedEnergy)
                    baselineSamples++
                    if (baselineSamples == BASELINE_CHUNKS) {
                        // 使用修剪均值：排序后去掉最高/最低 25%，取中间 50%
                        val sorted = baselineCollector.sorted()
                        val trimCount = BASELINE_CHUNKS / 4 // 10
                        var trimmedSum = 0f
                        for (i in trimCount until BASELINE_CHUNKS - trimCount) {
                            trimmedSum += sorted[i]
                        }
                        val baselineEnergy = trimmedSum / (BASELINE_CHUNKS - trimCount * 2)
                        peakEnergy = max(baselineEnergy * 4f, 0.5f)
                        onLevelUpdate(0f)
                        baselineCollector.clear() // 释放内存
                    }
                    continue
                }

                // ========== 阈值判断 ==========
                val relativeEnergy = normalizedEnergy / peakEnergy.coerceAtLeast(0.01f)
                val displayLevel = relativeEnergy.coerceAtMost(1f)
                onLevelUpdate(displayLevel)

                val isLoud = relativeEnergy > ENERGY_THRESHOLD
                val isContinuousLoud = relativeEnergy > CONTINUOUS_THRESHOLD

                // ========== 策略A：间歇模式检测 ==========
                when (patternState) {
                    0 -> {
                        // 等待"响"开始
                        if (isLoud) {
                            consecutiveOnChunks = 1
                            consecutiveOffChunks = 0
                            patternState = 1
                        }
                    }
                    1 -> {
                        // 正在"响"
                        if (isLoud) {
                            consecutiveOnChunks++
                            // 防止"响"过长卡死状态机
                            if (consecutiveOnChunks > RING_ON_MAX_CHUNKS) {
                                resetPattern()
                            }
                        } else {
                            // "响"结束，检查长度是否合理
                            if (consecutiveOnChunks in RING_ON_MIN_CHUNKS..RING_ON_MAX_CHUNKS) {
                                consecutiveOffChunks = 1
                                patternState = 2
                                ringCycleCount++
                            } else {
                                // 太短（杂音）或太长（非铃声），重置
                                resetPattern()
                            }
                        }
                    }
                    2 -> {
                        // 正在"停"
                        if (isLoud) {
                            // 又开始响了，检查间隔是否合理
                            if (consecutiveOffChunks in RING_OFF_MIN_CHUNKS..RING_OFF_MAX_CHUNKS) {
                                // 合理间隔 → 新"响"周期开始
                                consecutiveOnChunks = 1
                                patternState = 1
                            } else {
                                // 间隔不合理 → 重置
                                resetPattern()
                            }
                        } else {
                            consecutiveOffChunks++
                            if (consecutiveOffChunks > RING_OFF_MAX_CHUNKS) {
                                // 停太久 → 重置
                                resetPattern()
                            }
                        }
                    }
                }

                // 策略A 触发：检测到足够多的完整响-停周期
                if (ringCycleCount >= MIN_RING_CYCLES &&
                    patternState == 1 &&
                    consecutiveOnChunks >= RING_ON_MIN_CHUNKS / 2
                ) {
                    onRingDetected()
                    resetPattern()
                    sustainedLoudChunks = 0
                    delay(5000) // 5 秒冷却
                }

                // ========== 策略B：持续音检测（座机等持续铃声） ==========
                if (isContinuousLoud) {
                    sustainedLoudChunks++
                    if (sustainedLoudChunks >= CONTINUOUS_RING_CHUNKS) {
                        // 持续响了 ≥3 秒，触发
                        onRingDetected()
                        sustainedLoudChunks = 0
                        resetPattern()
                        delay(8000) // 8 秒冷却（持续音易重复触发，设长一些）
                    }
                } else {
                    // 带迟滞的衰减：减少因短暂音量波动导致的误判
                    sustainedLoudChunks = (sustainedLoudChunks - 2).coerceAtLeast(0)
                }
            }
        }
    }

    private fun resetPattern() {
        patternState = 0
        consecutiveOnChunks = 0
        consecutiveOffChunks = 0
        ringCycleCount = 0
    }

    fun stop() {
        isRunning = false
        job?.cancel()
        job = null
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
    }
}

/**
 * 简单基-2 时域抽取 FFT（原地计算，无分配）
 */
class FFT(private val n: Int) {
    val real = FloatArray(n)
    val imag = FloatArray(n)

    // 预计算旋转因子
    private val cosTable: FloatArray
    private val sinTable: FloatArray

    init {
        cosTable = FloatArray(n / 2)
        sinTable = FloatArray(n / 2)
        for (i in 0 until n / 2) {
            val angle = -2.0 * PI * i / n
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }
    }

    fun forward(input: FloatArray) {
        require(input.size == n)
        // 加载数据
        for (i in 0 until n) {
            real[i] = input[i]
            imag[i] = 0f
        }
        // 位反转排序
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                // imag 都是 0，无需交换
            }
        }
        // 蝶形计算
        var step = 1
        while (step < n) {
            val halfStep = step
            val tableStep = n / (step * 2)
            var pos = 0
            while (pos < n) {
                for (k in 0 until halfStep) {
                    val idx = k + pos
                    val idx2 = idx + halfStep
                    val tReal = real[idx2] * cosTable[k * tableStep] -
                            imag[idx2] * sinTable[k * tableStep]
                    val tImag = real[idx2] * sinTable[k * tableStep] +
                            imag[idx2] * cosTable[k * tableStep]
                    real[idx2] = real[idx] - tReal
                    imag[idx2] = imag[idx] - tImag
                    real[idx] += tReal
                    imag[idx] += tImag
                }
                pos += step * 2
            }
            step *= 2
        }
    }
}
