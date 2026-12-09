(async function () {
  async function run(label, hw, useCanvas) {
    var iframe = document.querySelector('#game');
    var c = iframe.contentDocument.querySelector('canvas');
    var stream = c.captureStream(30);
    var track = stream.getVideoTracks()[0];
    var proc = new MediaStreamTrackProcessor({ track: track });
    var reader = proc.readable.getReader();
    var oc = useCanvas ? new OffscreenCanvas(1920, 1080) : null;
    var ctx = useCanvas ? oc.getContext('2d', { alpha: false, desynchronized: true }) : null;
    var bytes = 0, frames = 0, outs = 0;
    var cfg = { codec: 'avc1.640028', width: 1920, height: 1080, bitrate: 6000000, framerate: 30, latencyMode: 'realtime', avc: { format: 'avc' } };
    if (hw) cfg.hardwareAcceleration = 'prefer-hardware';
    var sup = await VideoEncoder.isConfigSupported(cfg);
    var enc = new VideoEncoder({
      output: function (chunk) { outs++; bytes += chunk.byteLength; },
      error: function (e) { console.warn('enc err', e && e.message); }
    });
    enc.configure(cfg);
    var t0 = performance.now();
    while (frames < 40 && performance.now() - t0 < 8000) {
      var r = await reader.read();
      if (r.done) break;
      var f = r.value;
      var vf;
      if (useCanvas) {
        ctx.drawImage(f, 0, 0, 1920, 1080);
        vf = new VideoFrame(oc, { timestamp: f.timestamp });
      } else {
        vf = f;
      }
      enc.encode(vf, { keyFrame: frames === 0 });
      if (useCanvas) vf.close();
      f.close();
      frames++;
    }
    await enc.flush();
    enc.close();
    try { reader.releaseLock(); } catch (e) { }
    try { track.stop(); } catch (e) { }
    return { label: label, supported: !!(sup && sup.supported), impl: sup && sup.hardwareAcceleration, frames: frames, outs: outs, perFrame: outs ? Math.round(bytes / outs) : 0, kbps: Math.round(bytes * 8 / Math.max(1, (performance.now() - t0) / 1000) / 1000) };
  }
  var out = [];
  out.push(await run('canvas+preferHW', true, true));
  out.push(await run('canvas+default', false, true));
  out.push(await run('direct+preferHW', true, false));
  out.push(await run('direct+default', false, false));
  return out;
})()
