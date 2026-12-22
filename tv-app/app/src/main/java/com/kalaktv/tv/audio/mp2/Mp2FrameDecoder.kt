package com.kalaktv.tv.audio.mp2

/*
 * MPEG-1 Layer II（MP2）解码核心：纯 Kotlin，无 Android 依赖，可在 JVM 单测里直接跑。
 *
 * 移植自 pl_mpeg 的音频部分（plm_audio_*），pl_mpeg 本身基于 Martin J. Fiedler 的 kjmp2。
 *   pl_mpeg: https://github.com/phoboslab/pl_mpeg   MIT License
 *   Copyright (c) Dominic Szablewski；pl_mpeg 的音频部分基于 Martin J. Fiedler 的 kjmp2
 * 许可证全文见 assets/licenses/mit-pl_mpeg.txt（关于页可看）。
 *
 * 与 pl_mpeg 的差别：
 *  - 输入是已切好的整帧（media3 的 TS 提取器按帧给样本），不做流缓冲；输入里有多帧时由调用方逐帧喂。
 *  - 帧头不通过 / 帧数据不足的帧丢弃（返回 false），不抛异常；下一帧照常解。
 *  - 单声道输出 1 声道（pl_mpeg 复制成立体声）。
 *  - 输出 16 位整数 PCM，不输出浮点。
 *  - 只支持 MPEG-1 Layer II（44.1 / 48 / 32 kHz）。MPEG-2 低采样率（LSF）pl_mpeg 也不支持，当作坏帧丢弃。
 */
class Mp2FrameDecoder {
    /** 最近一帧的声道数（1 或 2）与采样率；未解过任何帧时为 0。 */
    var channels = 0
        private set
    var sampleRate = 0
        private set

    private val allocation = Array(2) { IntArray(32) }          // 量化表序号（1 起），0 = 没分配比特
    private val scaleFactorInfo = Array(2) { IntArray(32) }
    private val scaleFactor = Array(2) { IntArray(32 * 3) }      // [子带 * 3 + 段]
    private val sample = Array(2) { IntArray(32 * 3) }           // [子带 * 3 + 时隙]
    private val d = FloatArray(1024)
    private val v = Array(2) { FloatArray(1024) }
    private val u = FloatArray(32)
    private var vPos = 0

    // 位读取（越界读 0，不抛异常；整帧解完后由 decodeFrame 判断是否读越界）
    private var buf = ByteArray(0)
    private var bitPos = 0
    private var bitEnd = 0

    init {
        System.arraycopy(SYNTHESIS_WINDOW, 0, d, 0, 512)
        System.arraycopy(SYNTHESIS_WINDOW, 0, d, 512, 512)
    }

    /** 清空合成滤波器历史（seek / flush 之后调用），避免上一段的尾巴漏进新位置。 */
    fun reset() {
        vPos = 0
        v[0].fill(0f)
        v[1].fill(0f)
    }

    /** 在 [data] 的 [offset, offset+length) 里找下一个同步字起点（0xFF 后跟 0xFC/0xFD = MPEG-1 Layer II）；找不到返回 -1。 */
    fun findSync(data: ByteArray, offset: Int, length: Int): Int {
        var i = offset
        val end = offset + length - 1
        while (i < end) {
            if (data[i] == 0xFF.toByte() && (data[i + 1].toInt() and 0xFE) == 0xFC) return i
            i++
        }
        return -1
    }

    /** [pos] 处帧头给出的整帧字节数；不是合法的 MPEG-1 Layer II 帧头返回 0。 */
    fun frameSize(data: ByteArray, pos: Int, avail: Int): Int {
        if (avail < 4) return 0
        val b1 = data[pos + 1].toInt() and 0xFF
        val b2 = data[pos + 2].toInt() and 0xFF
        if (data[pos] != 0xFF.toByte() || (b1 and 0xFE) != 0xFC) return 0
        val bitrateIndex = (b2 shr 4) - 1
        if (bitrateIndex < 0 || bitrateIndex > 13) return 0
        val srIndex = (b2 shr 2) and 3
        if (srIndex == 3) return 0
        val padding = (b2 shr 1) and 1
        return 144000 * BIT_RATE[bitrateIndex] / SAMPLE_RATE[srIndex] + padding
    }

    /**
     * 解 [data] 里 [pos] 处的一整帧：写 SAMPLES_PER_FRAME * 声道数 个 16 位样本（交错）到 [out]。
     * 成功返回 true；帧头非法 / 帧不完整返回 false（[out] 内容无效）。
     */
    fun decodeFrame(data: ByteArray, pos: Int, out: ShortArray): Boolean {
        val size = frameSize(data, pos, data.size - pos)
        if (size == 0 || pos + size > data.size) return false
        buf = data
        bitPos = pos * 8 + 11            // 跳过 11 位同步字
        bitEnd = (pos + size) * 8

        val version = read(2)
        val layer = read(2)
        val hasCrc = read(1) == 0
        if (version != 3 || layer != 2) return false
        val bitrateIndex = read(4) - 1
        val srIndex = read(2)
        bitPos += 2                      // padding、private
        val mode = read(2)
        val bound0 = if (mode == MODE_JOINT_STEREO) (read(2) + 1) shl 2 else { bitPos += 2; if (mode == MODE_MONO) 0 else 32 }
        bitPos += 4                      // 版权、原版、强调
        if (hasCrc) bitPos += 16

        val mono = mode == MODE_MONO
        channels = if (mono) 1 else 2
        sampleRate = SAMPLE_RATE[srIndex]

        // 量化表查找
        val tab1 = if (mono) 0 else 1
        val tab2 = QUANT_LUT_STEP_1[tab1][bitrateIndex]
        var tab3 = QUANT_LUT_STEP_2[tab2][srIndex]
        val sblimit = tab3 and 63
        tab3 = tab3 shr 6
        val bound = if (bound0 > sblimit) sblimit else bound0

        // 比特分配
        for (sb in 0 until bound) {
            allocation[0][sb] = readAllocation(sb, tab3)
            allocation[1][sb] = readAllocation(sb, tab3)
        }
        for (sb in bound until sblimit) {
            val a = readAllocation(sb, tab3)
            allocation[0][sb] = a
            allocation[1][sb] = a
        }
        // 缩放因子选择信息
        val nch = channels
        for (sb in 0 until sblimit) {
            for (ch in 0 until nch) {
                if (allocation[ch][sb] != 0) scaleFactorInfo[ch][sb] = read(2)
            }
            if (mono) scaleFactorInfo[1][sb] = scaleFactorInfo[0][sb]
        }
        // 缩放因子
        for (sb in 0 until sblimit) {
            for (ch in 0 until nch) {
                if (allocation[ch][sb] != 0) {
                    val sf = scaleFactor[ch]
                    val o = sb * 3
                    when (scaleFactorInfo[ch][sb]) {
                        0 -> { sf[o] = read(6); sf[o + 1] = read(6); sf[o + 2] = read(6) }
                        1 -> { val a = read(6); sf[o] = a; sf[o + 1] = a; sf[o + 2] = read(6) }
                        2 -> { val a = read(6); sf[o] = a; sf[o + 1] = a; sf[o + 2] = a }
                        3 -> { sf[o] = read(6); val a = read(6); sf[o + 1] = a; sf[o + 2] = a }
                    }
                }
            }
            if (mono) {
                for (k in 0..2) scaleFactor[1][sb * 3 + k] = scaleFactor[0][sb * 3 + k]
            }
        }

        // 系数输入与重建
        var outPos = 0
        for (part in 0 until 3) {
            for (granule in 0 until 4) {
                for (sb in 0 until bound) {
                    readSamples(0, sb, part)
                    readSamples(1, sb, part)
                }
                for (sb in bound until sblimit) {
                    // intensity stereo：两声道共享同一份量化样本，但缩放因子各自一份（ISO 11172-3）。
                    // pl_mpeg 在这里把声道 0 反量化后的结果整份复制给声道 1，声道 1 的缩放因子被丢掉；
                    // 这里读一次原始量化值，分别按各自的缩放因子反量化。
                    readSamples(0, sb, part, shareWith = 1)
                }
                for (sb in sblimit until 32) {
                    for (k in 0..2) { sample[0][sb * 3 + k] = 0; sample[1][sb * 3 + k] = 0 }
                }

                // 合成滤波
                for (p in 0 until 3) {
                    vPos = (vPos - 64) and 1023
                    for (ch in 0 until nch) {
                        val vc = v[ch]
                        idct36(sample[ch], p, vc, vPos)
                        u.fill(0f)
                        var dIndex = 512 - (vPos shr 1)
                        var vIndex = (vPos % 128) shr 1
                        while (vIndex < 1024) {
                            for (i in 0 until 32) u[i] += d[dIndex++] * vc[vIndex++]
                            vIndex += 128 - 32
                            dIndex += 64 - 32
                        }
                        dIndex -= 512 - 32
                        vIndex = (128 - 32 + 1024) - vIndex
                        while (vIndex < 1024) {
                            for (i in 0 until 32) u[i] += d[dIndex++] * vc[vIndex++]
                            vIndex += 128 - 32
                            dIndex += 64 - 32
                        }
                        // 输出（pl_mpeg 的浮点 / -1090519040 即归一到 [-1,1)，这里再 * 32768 转 16 位并截断）
                        for (j in 0 until 32) {
                            val s = u[j] * OUT_SCALE
                            out[(outPos + j) * nch + ch] = (if (s > 32767f) 32767f else if (s < -32768f) -32768f else s).let { Math.round(it).toShort() }
                        }
                    }
                    outPos += 32
                }
            }
        }
        return bitPos <= bitEnd
    }

    private fun read(n: Int): Int {
        var r = 0
        var left = n
        while (left > 0) {
            val byteIdx = bitPos shr 3
            val avail = 8 - (bitPos and 7)
            val take = if (left < avail) left else avail
            val b = if (bitPos < bitEnd && byteIdx < buf.size) buf[byteIdx].toInt() and 0xFF else 0
            r = (r shl take) or ((b shr (avail - take)) and ((1 shl take) - 1))
            bitPos += take
            left -= take
        }
        return r
    }

    private fun readAllocation(sb: Int, tab3: Int): Int {
        val tab4 = QUANT_LUT_STEP_3[tab3][sb]
        val qtab = QUANT_LUT_STEP_4[tab4 and 15][read(tab4 shr 4)]
        return qtab   // 0 = 没分配；否则是 QUANT_TAB 的 1 起序号
    }

    private val raw = IntArray(3)

    /** 读 [ch] 的 [sb] 子带一个时段（3 个样本）的量化值并反量化；[shareWith] >= 0 时同一份量化值再按那个声道自己的缩放因子反量化一份。 */
    private fun readSamples(ch: Int, sb: Int, part: Int, shareWith: Int = -1) {
        val qi = allocation[ch][sb]
        val o = sb * 3
        if (qi == 0) {
            sample[ch][o] = 0; sample[ch][o + 1] = 0; sample[ch][o + 2] = 0
            if (shareWith >= 0) { sample[shareWith][o] = 0; sample[shareWith][o + 1] = 0; sample[shareWith][o + 2] = 0 }
            return
        }
        val levels = QUANT_LEVELS[qi - 1]
        val bits = QUANT_BITS[qi - 1]
        if (QUANT_GROUP[qi - 1]) {
            var value = read(bits)
            raw[0] = value % levels
            value /= levels
            raw[1] = value % levels
            raw[2] = value / levels
        } else {
            raw[0] = read(bits)
            raw[1] = read(bits)
            raw[2] = read(bits)
        }
        dequantize(ch, o, part, levels)
        if (shareWith >= 0) dequantize(shareWith, o, part, levels)
    }

    /** 把 [raw] 里的 3 个量化值按 [ch] 在 [part] 段的缩放因子反量化，写入 sample[ch][o..o+2]。 */
    private fun dequantize(ch: Int, o: Int, part: Int, levels: Int) {
        var sf = scaleFactor[ch][o + part]
        // 解缩放因子
        if (sf == 63) {
            sf = 0
        } else {
            val shift = sf / 3
            sf = (SCALEFACTOR_BASE[sf % 3] + ((1 shl shift) shr 1)) shr shift
        }
        val smp = sample[ch]
        // 后乘
        // 与 pl_mpeg 的差别：pl_mpeg 用 scale = 65536 / (levels + 1)，漏了标准 ISO 11172-3 表 3-B.4 的系数 C = (levels + 1) / levels，
        // 低位数量化器（3 / 5 / 7 / 9 / 15 级）的子带会偏低 25% ~ 6%，高频整体被削弱（与 ffmpeg 对比 SNR 只有约 24 dB）。
        // 这里 (adj - s) * 65536 / levels 把 C 带上；(adj - s) 最大 2^15，左移 16 位刚好不溢出 Int。
        val adj = ((levels + 1) shr 1) - 1
        for (k in 0..2) {
            val value = ((adj - raw[k]) shl 16) / levels
            smp[o + k] = (value * (sf shr 12) + ((value * (sf and 4095) + 2048) shr 12)) shr 8   // 比 pl_mpeg 少移 4 位，子带样本多留 4 位精度（最大约 2^20，不溢出）
        }
    }

    private fun idct36(s: IntArray, ss: Int, d: FloatArray, dp: Int) {
        var t01 = ((s[0 + ss] + s[93 + ss]).toFloat())
        var t02 = ((s[0 + ss] - s[93 + ss]).toFloat()) * 0.500602998235f
        var t03 = ((s[3 + ss] + s[90 + ss]).toFloat())
        var t04 = ((s[3 + ss] - s[90 + ss]).toFloat()) * 0.505470959898f
        var t05 = ((s[6 + ss] + s[87 + ss]).toFloat())
        var t06 = ((s[6 + ss] - s[87 + ss]).toFloat()) * 0.515447309923f
        var t07 = ((s[9 + ss] + s[84 + ss]).toFloat())
        var t08 = ((s[9 + ss] - s[84 + ss]).toFloat()) * 0.53104259109f
        var t09 = ((s[12 + ss] + s[81 + ss]).toFloat())
        var t10 = ((s[12 + ss] - s[81 + ss]).toFloat()) * 0.553103896034f
        var t11 = ((s[15 + ss] + s[78 + ss]).toFloat())
        var t12 = ((s[15 + ss] - s[78 + ss]).toFloat()) * 0.582934968206f
        var t13 = ((s[18 + ss] + s[75 + ss]).toFloat())
        var t14 = ((s[18 + ss] - s[75 + ss]).toFloat()) * 0.622504123036f
        var t15 = ((s[21 + ss] + s[72 + ss]).toFloat())
        var t16 = ((s[21 + ss] - s[72 + ss]).toFloat()) * 0.674808341455f
        var t17 = ((s[24 + ss] + s[69 + ss]).toFloat())
        var t18 = ((s[24 + ss] - s[69 + ss]).toFloat()) * 0.744536271002f
        var t19 = ((s[27 + ss] + s[66 + ss]).toFloat())
        var t20 = ((s[27 + ss] - s[66 + ss]).toFloat()) * 0.839349645416f
        var t21 = ((s[30 + ss] + s[63 + ss]).toFloat())
        var t22 = ((s[30 + ss] - s[63 + ss]).toFloat()) * 0.972568237862f
        var t23 = ((s[33 + ss] + s[60 + ss]).toFloat())
        var t24 = ((s[33 + ss] - s[60 + ss]).toFloat()) * 1.16943993343f
        var t25 = ((s[36 + ss] + s[57 + ss]).toFloat())
        var t26 = ((s[36 + ss] - s[57 + ss]).toFloat()) * 1.48416461631f
        var t27 = ((s[39 + ss] + s[54 + ss]).toFloat())
        var t28 = ((s[39 + ss] - s[54 + ss]).toFloat()) * 2.05778100995f
        var t29 = ((s[42 + ss] + s[51 + ss]).toFloat())
        var t30 = ((s[42 + ss] - s[51 + ss]).toFloat()) * 3.40760841847f
        var t31 = ((s[45 + ss] + s[48 + ss]).toFloat())
        var t32 = ((s[45 + ss] - s[48 + ss]).toFloat()) * 10.1900081235f
        var t33 = t01 + t31
        t31 = (t01 - t31) * 0.502419286188f
        t01 = t03 + t29
        t29 = (t03 - t29) * 0.52249861494f
        t03 = t05 + t27
        t27 = (t05 - t27) * 0.566944034816f
        t05 = t07 + t25
        t25 = (t07 - t25) * 0.64682178336f
        t07 = t09 + t23
        t23 = (t09 - t23) * 0.788154623451f
        t09 = t11 + t21
        t21 = (t11 - t21) * 1.06067768599f
        t11 = t13 + t19
        t19 = (t13 - t19) * 1.72244709824f
        t13 = t15 + t17
        t17 = (t15 - t17) * 5.10114861869f
        t15 = t33 + t13
        t13 = (t33 - t13) * 0.509795579104f
        t33 = t01 + t11
        t01 = (t01 - t11) * 0.601344886935f
        t11 = t03 + t09
        t09 = (t03 - t09) * 0.899976223136f
        t03 = t05 + t07
        t07 = (t05 - t07) * 2.56291544774f
        t05 = t15 + t03
        t15 = (t15 - t03) * 0.541196100146f
        t03 = t33 + t11
        t11 = (t33 - t11) * 1.30656296488f
        t33 = t05 + t03
        t05 = (t05 - t03) * 0.707106781187f
        t03 = t15 + t11
        t15 = (t15 - t11) * 0.707106781187f
        t03 += t15
        t11 = t13 + t07
        t13 = (t13 - t07) * 0.541196100146f
        t07 = t01 + t09
        t09 = (t01 - t09) * 1.30656296488f
        t01 = t11 + t07
        t07 = (t11 - t07) * 0.707106781187f
        t11 = t13 + t09
        t13 = (t13 - t09) * 0.707106781187f
        t11 += t13
        t01 += t11
        t11 += t07
        t07 += t13
        t09 = t31 + t17
        t31 = (t31 - t17) * 0.509795579104f
        t17 = t29 + t19
        t29 = (t29 - t19) * 0.601344886935f
        t19 = t27 + t21
        t21 = (t27 - t21) * 0.899976223136f
        t27 = t25 + t23
        t23 = (t25 - t23) * 2.56291544774f
        t25 = t09 + t27
        t09 = (t09 - t27) * 0.541196100146f
        t27 = t17 + t19
        t19 = (t17 - t19) * 1.30656296488f
        t17 = t25 + t27
        t27 = (t25 - t27) * 0.707106781187f
        t25 = t09 + t19
        t19 = (t09 - t19) * 0.707106781187f
        t25 += t19
        t09 = t31 + t23
        t31 = (t31 - t23) * 0.541196100146f
        t23 = t29 + t21
        t21 = (t29 - t21) * 1.30656296488f
        t29 = t09 + t23
        t23 = (t09 - t23) * 0.707106781187f
        t09 = t31 + t21
        t31 = (t31 - t21) * 0.707106781187f
        t09 += t31
        t29 += t09
        t09 += t23
        t23 += t31
        t17 += t29
        t29 += t25
        t25 += t09
        t09 += t27
        t27 += t23
        t23 += t19
        t19 += t31
        t21 = t02 + t32
        t02 = (t02 - t32) * 0.502419286188f
        t32 = t04 + t30
        t04 = (t04 - t30) * 0.52249861494f
        t30 = t06 + t28
        t28 = (t06 - t28) * 0.566944034816f
        t06 = t08 + t26
        t08 = (t08 - t26) * 0.64682178336f
        t26 = t10 + t24
        t10 = (t10 - t24) * 0.788154623451f
        t24 = t12 + t22
        t22 = (t12 - t22) * 1.06067768599f
        t12 = t14 + t20
        t20 = (t14 - t20) * 1.72244709824f
        t14 = t16 + t18
        t16 = (t16 - t18) * 5.10114861869f
        t18 = t21 + t14
        t14 = (t21 - t14) * 0.509795579104f
        t21 = t32 + t12
        t32 = (t32 - t12) * 0.601344886935f
        t12 = t30 + t24
        t24 = (t30 - t24) * 0.899976223136f
        t30 = t06 + t26
        t26 = (t06 - t26) * 2.56291544774f
        t06 = t18 + t30
        t18 = (t18 - t30) * 0.541196100146f
        t30 = t21 + t12
        t12 = (t21 - t12) * 1.30656296488f
        t21 = t06 + t30
        t30 = (t06 - t30) * 0.707106781187f
        t06 = t18 + t12
        t12 = (t18 - t12) * 0.707106781187f
        t06 += t12
        t18 = t14 + t26
        t26 = (t14 - t26) * 0.541196100146f
        t14 = t32 + t24
        t24 = (t32 - t24) * 1.30656296488f
        t32 = t18 + t14
        t14 = (t18 - t14) * 0.707106781187f
        t18 = t26 + t24
        t24 = (t26 - t24) * 0.707106781187f
        t18 += t24
        t32 += t18
        t18 += t14
        t26 = t14 + t24
        t14 = t02 + t16
        t02 = (t02 - t16) * 0.509795579104f
        t16 = t04 + t20
        t04 = (t04 - t20) * 0.601344886935f
        t20 = t28 + t22
        t22 = (t28 - t22) * 0.899976223136f
        t28 = t08 + t10
        t10 = (t08 - t10) * 2.56291544774f
        t08 = t14 + t28
        t14 = (t14 - t28) * 0.541196100146f
        t28 = t16 + t20
        t20 = (t16 - t20) * 1.30656296488f
        t16 = t08 + t28
        t28 = (t08 - t28) * 0.707106781187f
        t08 = t14 + t20
        t20 = (t14 - t20) * 0.707106781187f
        t08 += t20
        t14 = t02 + t10
        t02 = (t02 - t10) * 0.541196100146f
        t10 = t04 + t22
        t22 = (t04 - t22) * 1.30656296488f
        t04 = t14 + t10
        t10 = (t14 - t10) * 0.707106781187f
        t14 = t02 + t22
        t02 = (t02 - t22) * 0.707106781187f
        t14 += t02
        t04 += t14
        t14 += t10
        t10 += t02
        t16 += t04
        t04 += t08
        t08 += t14
        t14 += t28
        t28 += t10
        t10 += t20
        t20 += t02
        t21 += t16
        t16 += t32
        t32 += t04
        t04 += t06
        t06 += t08
        t08 += t18
        t18 += t14
        t14 += t30
        t30 += t28
        t28 += t26
        t26 += t10
        t10 += t12
        t12 += t20
        t20 += t24
        t24 += t02
        d[dp + 48] = -t33
        d[dp + 49] = -t21
        d[dp + 47] = -t21
        d[dp + 50] = -t17
        d[dp + 46] = -t17
        d[dp + 51] = -t16
        d[dp + 45] = -t16
        d[dp + 52] = -t01
        d[dp + 44] = -t01
        d[dp + 53] = -t32
        d[dp + 43] = -t32
        d[dp + 54] = -t29
        d[dp + 42] = -t29
        d[dp + 55] = -t04
        d[dp + 41] = -t04
        d[dp + 56] = -t03
        d[dp + 40] = -t03
        d[dp + 57] = -t06
        d[dp + 39] = -t06
        d[dp + 58] = -t25
        d[dp + 38] = -t25
        d[dp + 59] = -t08
        d[dp + 37] = -t08
        d[dp + 60] = -t11
        d[dp + 36] = -t11
        d[dp + 61] = -t18
        d[dp + 35] = -t18
        d[dp + 62] = -t09
        d[dp + 34] = -t09
        d[dp + 63] = -t14
        d[dp + 33] = -t14
        d[dp + 32] = -t05
        d[dp + 0] = t05
        d[dp + 31] = -t30
        d[dp + 1] = t30
        d[dp + 30] = -t27
        d[dp + 2] = t27
        d[dp + 29] = -t28
        d[dp + 3] = t28
        d[dp + 28] = -t07
        d[dp + 4] = t07
        d[dp + 27] = -t26
        d[dp + 5] = t26
        d[dp + 26] = -t23
        d[dp + 6] = t23
        d[dp + 25] = -t10
        d[dp + 7] = t10
        d[dp + 24] = -t15
        d[dp + 8] = t15
        d[dp + 23] = -t12
        d[dp + 9] = t12
        d[dp + 22] = -t19
        d[dp + 10] = t19
        d[dp + 21] = -t20
        d[dp + 11] = t20
        d[dp + 20] = -t13
        d[dp + 12] = t13
        d[dp + 19] = -t24
        d[dp + 13] = t24
        d[dp + 18] = -t31
        d[dp + 14] = t31
        d[dp + 17] = -t02
        d[dp + 15] = t02
        d[dp + 16] = 0.0f
    }

    companion object {
        const val SAMPLES_PER_FRAME = 1152
        private const val MODE_JOINT_STEREO = 1
        private const val MODE_MONO = 3
        /**
         * 输出归一化：pl_mpeg 除以 -1090519040（= 2^30 * 65/64），实测比 ffmpeg 低 1.5% 左右（纯音幅度 4039 对 4118，
         * 去掉 65/64 后纯音通道 SNR 从约 30 dB 升到 48 dB），这里取 -2^30，再因子带样本多留 4 位精度除以 16 = -2^34；负号已含在 idct 的符号里。再乘 32768 变 16 位。
         */
        private const val OUT_SCALE = 32768f / -17179869184.0f

        private val SAMPLE_RATE = intArrayOf(44100, 48000, 32000, 0)
        private val BIT_RATE = intArrayOf(32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
        private val SCALEFACTOR_BASE = intArrayOf(0x02000000, 0x01965FEA, 0x01428A30)

        private val QUANT_LUT_STEP_1 = arrayOf(
            intArrayOf(0, 0, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2),   // 单声道
            intArrayOf(0, 0, 0, 0, 0, 0, 1, 1, 1, 2, 2, 2, 2, 2),   // 立体声（按每声道码率）
        )
        private const val TAB_A = 27 or 64
        private const val TAB_B = 30 or 64
        private const val TAB_C = 8
        private const val TAB_D = 12
        private val QUANT_LUT_STEP_2 = arrayOf(
            intArrayOf(TAB_C, TAB_C, TAB_D),
            intArrayOf(TAB_A, TAB_A, TAB_A),
            intArrayOf(TAB_B, TAB_A, TAB_B),
        )
        private val QUANT_LUT_STEP_3 = arrayOf(
            intArrayOf(0x44, 0x44, 0x34, 0x34, 0x34, 0x34, 0x34, 0x34, 0x34, 0x34, 0x34, 0x34),
            intArrayOf(
                0x43, 0x43, 0x43,
                0x42, 0x42, 0x42, 0x42, 0x42, 0x42, 0x42, 0x42,
                0x31, 0x31, 0x31, 0x31, 0x31, 0x31, 0x31, 0x31, 0x31, 0x31, 0x31, 0x31,
                0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20,
            ),
            // MPEG-2 LSF 表（ISO 13818-3 B.2）；本解码器不支持 LSF，不会用到，保留与 pl_mpeg 一致
            intArrayOf(
                0x45, 0x45, 0x45, 0x45,
                0x34, 0x34, 0x34, 0x34, 0x34, 0x34, 0x34,
                0x24, 0x24, 0x24, 0x24, 0x24, 0x24, 0x24, 0x24, 0x24, 0x24,
                0x24, 0x24, 0x24, 0x24, 0x24, 0x24, 0x24, 0x24, 0x24,
            ),
        )
        private val QUANT_LUT_STEP_4 = arrayOf(
            intArrayOf(0, 1, 2, 17),
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 17),
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 17),
            intArrayOf(0, 1, 3, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17),
            intArrayOf(0, 1, 2, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 17),
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        )
        // 量化器规格（pl_mpeg 的 PLM_AUDIO_QUANT_TAB）：levels / 是否 3 样本打包 / 位数
        private val QUANT_LEVELS = intArrayOf(3, 5, 7, 9, 15, 31, 63, 127, 255, 511, 1023, 2047, 4095, 8191, 16383, 32767, 65535)
        private val QUANT_GROUP = booleanArrayOf(true, true, false, true, false, false, false, false, false, false, false, false, false, false, false, false, false)
        private val QUANT_BITS = intArrayOf(5, 7, 3, 10, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)

        /** ISO 11172-3 表 3-B.3 合成窗（与 pl_mpeg 相同的 512 项，后半符号约定见 pl_mpeg）。 */
        private val SYNTHESIS_WINDOW = floatArrayOf(
        0.0f, -0.5f, -0.5f, -0.5f, -0.5f, -0.5f, -0.5f, -1.0f,
        -1.0f, -1.0f, -1.0f, -1.5f, -1.5f, -2.0f, -2.0f, -2.5f,
        -2.5f, -3.0f, -3.5f, -3.5f, -4.0f, -4.5f, -5.0f, -5.5f,
        -6.5f, -7.0f, -8.0f, -8.5f, -9.5f, -10.5f, -12.0f, -13.0f,
        -14.5f, -15.5f, -17.5f, -19.0f, -20.5f, -22.5f, -24.5f, -26.5f,
        -29.0f, -31.5f, -34.0f, -36.5f, -39.5f, -42.5f, -45.5f, -48.5f,
        -52.0f, -55.5f, -58.5f, -62.5f, -66.0f, -69.5f, -73.5f, -77.0f,
        -80.5f, -84.5f, -88.0f, -91.5f, -95.0f, -98.0f, -101.0f, -104.0f,
        106.5f, 109.0f, 111.0f, 112.5f, 113.5f, 114.0f, 114.0f, 113.5f,
        112.0f, 110.5f, 107.5f, 104.0f, 100.0f, 94.5f, 88.5f, 81.5f,
        73.0f, 63.5f, 53.0f, 41.5f, 28.5f, 14.5f, -1.0f, -18.0f,
        -36.0f, -55.5f, -76.5f, -98.5f, -122.0f, -147.0f, -173.5f, -200.5f,
        -229.5f, -259.5f, -290.5f, -322.5f, -355.5f, -389.5f, -424.0f, -459.5f,
        -495.5f, -532.0f, -568.5f, -605.0f, -641.5f, -678.0f, -714.0f, -749.0f,
        -783.5f, -817.0f, -849.0f, -879.5f, -908.5f, -935.0f, -959.5f, -981.0f,
        -1000.5f, -1016.0f, -1028.5f, -1037.5f, -1042.5f, -1043.5f, -1040.0f, -1031.5f,
        1018.5f, 1000.0f, 976.0f, 946.5f, 911.0f, 869.5f, 822.0f, 767.5f,
        707.0f, 640.0f, 565.5f, 485.0f, 397.0f, 302.5f, 201.0f, 92.5f,
        -22.5f, -144.0f, -272.5f, -407.0f, -547.5f, -694.0f, -846.0f, -1003.0f,
        -1165.0f, -1331.5f, -1502.0f, -1675.5f, -1852.5f, -2031.5f, -2212.5f, -2394.0f,
        -2576.5f, -2758.5f, -2939.5f, -3118.5f, -3294.5f, -3467.5f, -3635.5f, -3798.5f,
        -3955.0f, -4104.5f, -4245.5f, -4377.5f, -4499.0f, -4609.5f, -4708.0f, -4792.5f,
        -4863.5f, -4919.0f, -4958.0f, -4979.5f, -4983.0f, -4967.5f, -4931.5f, -4875.0f,
        -4796.0f, -4694.5f, -4569.5f, -4420.0f, -4246.0f, -4046.0f, -3820.0f, -3567.0f,
        3287.0f, 2979.5f, 2644.0f, 2280.5f, 1888.0f, 1467.5f, 1018.5f, 541.0f,
        35.0f, -499.0f, -1061.0f, -1650.0f, -2266.5f, -2909.0f, -3577.0f, -4270.0f,
        -4987.5f, -5727.5f, -6490.0f, -7274.0f, -8077.5f, -8899.5f, -9739.0f, -10594.5f,
        -11464.5f, -12347.0f, -13241.0f, -14144.5f, -15056.0f, -15973.5f, -16895.5f, -17820.0f,
        -18744.5f, -19668.0f, -20588.0f, -21503.0f, -22410.5f, -23308.5f, -24195.0f, -25068.5f,
        -25926.5f, -26767.0f, -27589.0f, -28389.0f, -29166.5f, -29919.0f, -30644.5f, -31342.0f,
        -32009.5f, -32645.0f, -33247.0f, -33814.5f, -34346.0f, -34839.5f, -35295.0f, -35710.0f,
        -36084.5f, -36417.5f, -36707.5f, -36954.0f, -37156.5f, -37315.0f, -37428.0f, -37496.0f,
        37519.0f, 37496.0f, 37428.0f, 37315.0f, 37156.5f, 36954.0f, 36707.5f, 36417.5f,
        36084.5f, 35710.0f, 35295.0f, 34839.5f, 34346.0f, 33814.5f, 33247.0f, 32645.0f,
        32009.5f, 31342.0f, 30644.5f, 29919.0f, 29166.5f, 28389.0f, 27589.0f, 26767.0f,
        25926.5f, 25068.5f, 24195.0f, 23308.5f, 22410.5f, 21503.0f, 20588.0f, 19668.0f,
        18744.5f, 17820.0f, 16895.5f, 15973.5f, 15056.0f, 14144.5f, 13241.0f, 12347.0f,
        11464.5f, 10594.5f, 9739.0f, 8899.5f, 8077.5f, 7274.0f, 6490.0f, 5727.5f,
        4987.5f, 4270.0f, 3577.0f, 2909.0f, 2266.5f, 1650.0f, 1061.0f, 499.0f,
        -35.0f, -541.0f, -1018.5f, -1467.5f, -1888.0f, -2280.5f, -2644.0f, -2979.5f,
        3287.0f, 3567.0f, 3820.0f, 4046.0f, 4246.0f, 4420.0f, 4569.5f, 4694.5f,
        4796.0f, 4875.0f, 4931.5f, 4967.5f, 4983.0f, 4979.5f, 4958.0f, 4919.0f,
        4863.5f, 4792.5f, 4708.0f, 4609.5f, 4499.0f, 4377.5f, 4245.5f, 4104.5f,
        3955.0f, 3798.5f, 3635.5f, 3467.5f, 3294.5f, 3118.5f, 2939.5f, 2758.5f,
        2576.5f, 2394.0f, 2212.5f, 2031.5f, 1852.5f, 1675.5f, 1502.0f, 1331.5f,
        1165.0f, 1003.0f, 846.0f, 694.0f, 547.5f, 407.0f, 272.5f, 144.0f,
        22.5f, -92.5f, -201.0f, -302.5f, -397.0f, -485.0f, -565.5f, -640.0f,
        -707.0f, -767.5f, -822.0f, -869.5f, -911.0f, -946.5f, -976.0f, -1000.0f,
        1018.5f, 1031.5f, 1040.0f, 1043.5f, 1042.5f, 1037.5f, 1028.5f, 1016.0f,
        1000.5f, 981.0f, 959.5f, 935.0f, 908.5f, 879.5f, 849.0f, 817.0f,
        783.5f, 749.0f, 714.0f, 678.0f, 641.5f, 605.0f, 568.5f, 532.0f,
        495.5f, 459.5f, 424.0f, 389.5f, 355.5f, 322.5f, 290.5f, 259.5f,
        229.5f, 200.5f, 173.5f, 147.0f, 122.0f, 98.5f, 76.5f, 55.5f,
        36.0f, 18.0f, 1.0f, -14.5f, -28.5f, -41.5f, -53.0f, -63.5f,
        -73.0f, -81.5f, -88.5f, -94.5f, -100.0f, -104.0f, -107.5f, -110.5f,
        -112.0f, -113.5f, -114.0f, -114.0f, -113.5f, -112.5f, -111.0f, -109.0f,
        106.5f, 104.0f, 101.0f, 98.0f, 95.0f, 91.5f, 88.0f, 84.5f,
        80.5f, 77.0f, 73.5f, 69.5f, 66.0f, 62.5f, 58.5f, 55.5f,
        52.0f, 48.5f, 45.5f, 42.5f, 39.5f, 36.5f, 34.0f, 31.5f,
        29.0f, 26.5f, 24.5f, 22.5f, 20.5f, 19.0f, 17.5f, 15.5f,
        14.5f, 13.0f, 12.0f, 10.5f, 9.5f, 8.5f, 8.0f, 7.0f,
        6.5f, 5.5f, 5.0f, 4.5f, 4.0f, 3.5f, 3.5f, 3.0f,
        2.5f, 2.5f, 2.0f, 2.0f, 1.5f, 1.5f, 1.0f, 1.0f,
        1.0f, 1.0f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f,
        )
    }
}
