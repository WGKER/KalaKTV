// AudioWorklet：把 128 帧的 Float32 块攒成 batch 帧一包，转 Int16 后发给主线程。
// 包格式（docs/m3-protocol.md 第 2 节，小端）：u32 序号 | u32 采样率 | int16[] 单声道样本
// 移植自 spike/web/pcm-worklet.js；新增 {t:'reset'}：新 offer 时序号归零。
class PcmSender extends AudioWorkletProcessor {
  constructor(options) {
    super();
    const o = options.processorOptions || {};
    this.batch = o.batch || 256;
    this.rate = o.sampleRate || sampleRate;
    this.seq = 0;
    this.buf = new Int16Array(this.batch);
    this.n = 0;
    this.port.onmessage = (e) => {
      if (e.data && e.data.t === 'reset') { this.seq = 0; this.n = 0; }
    };
  }
  process(inputs) {
    const ch = inputs[0] && inputs[0][0];
    if (!ch) return true;
    for (let i = 0; i < ch.length; i++) {
      let s = ch[i];
      s = s < -1 ? -1 : s > 1 ? 1 : s;
      this.buf[this.n++] = s < 0 ? s * 32768 : s * 32767;
      if (this.n === this.batch) {
        const out = new ArrayBuffer(8 + this.batch * 2);
        const dv = new DataView(out);
        dv.setUint32(0, this.seq++ >>> 0, true);
        dv.setUint32(4, this.rate, true);
        new Int16Array(out, 8).set(this.buf);
        this.port.postMessage(out, [out]);
        this.n = 0;
      }
    }
    return true;
  }
}
registerProcessor('pcm-sender', PcmSender);
