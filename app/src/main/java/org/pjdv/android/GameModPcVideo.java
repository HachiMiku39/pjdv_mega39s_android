package org.pjdv.android;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Hardware-accelerated Android USM (IVF/VP9) -> MP4 (H.264) transcoder using
 * MediaCodec surface-to-surface pipeline (VP9 decoder -> H.264 encoder -> MediaMuxer).
 * Zero external FFmpeg/libvpx binary and zero CPU pixel copies.
 */
final class GameModPcVideo {
    private static final String MIME_VP9 = "video/x-vnd.on2.vp9";
    private static final String MIME_AVC = "video/avc";
    private static final long TIMEOUT_US = 10_000L;

    private GameModPcVideo() {}

    static void convert(Path sourceUsm, Path outputMp4) throws IOException {
        Files.deleteIfExists(outputMp4);
        Files.createDirectories(outputMp4.getParent());
        final String label = sourceUsm.getFileName().toString();
        final Session[] holder = new Session[1];
        boolean ok = false;
        try {
            int frames = GameModUsm.demux(sourceUsm, new GameModUsm.FrameSink() {
                @Override
                public void onHeader(GameModUsm.Info info) throws IOException {
                    GameModStore.log("INFO", String.format(Locale.ROOT,
                            "USM->MP4: %s (%dx%d %.2ffps)",
                            label, info.width, info.height, (double) info.rate / info.scale));
                    holder[0] = new Session(outputMp4, info, label);
                }

                @Override
                public void onFrame(byte[] vp9Data, long stamp, long fileOffset, long fileTotal) throws IOException {
                    holder[0].feedFrame(vp9Data, stamp, fileOffset, fileTotal);
                }
            });
            if (holder[0] == null) throw new IOException("No video stream in " + label);
            holder[0].finish();
            GameModStore.log("OK", "USM->MP4 done: " + label + " (" + frames + " frames)");
            ok = true;
        } finally {
            if (holder[0] != null) holder[0].release();
            if (!ok) {
                try { Files.deleteIfExists(outputMp4); } catch (IOException ignored) {}
            }
        }
    }

    private static final class Session {
        private final GameModUsm.Info info;
        private final String label;
        private final MediaCodec decoder;
        private final MediaCodec encoder;
        private final Surface inputSurface;
        private final MediaMuxer muxer;
        private final MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
        private final MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
        private int trackIndex = -1;
        private boolean muxerStarted = false;
        private long lastLogMs = 0L;
        private long decodedCount = 0L;

        Session(Path outputMp4, GameModUsm.Info info, String label) throws IOException {
            this.info = info;
            this.label = label;
            int fps = Math.max(1, Math.min(60, Math.round((float) info.rate / Math.max(1, info.scale))));
            int encW = info.width & ~1;
            int encH = info.height & ~1;
            if (encW < 2 || encH < 2) throw new IOException("Unsupported video dimensions: " + info.width + "x" + info.height);

            MediaCodec enc = null, dec = null;
            Surface surf = null;
            MediaMuxer mux = null;
            try {
                enc = MediaCodec.createEncoderByType(MIME_AVC);
                MediaFormat encFmt = MediaFormat.createVideoFormat(MIME_AVC, encW, encH);
                encFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                encFmt.setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000);
                encFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                encFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                surf = enc.createInputSurface();
                enc.start();

                dec = MediaCodec.createDecoderByType(MIME_VP9);
                MediaFormat decFmt = MediaFormat.createVideoFormat(MIME_VP9, info.width, info.height);
                dec.configure(decFmt, surf, null, 0);
                dec.start();

                mux = new MediaMuxer(outputMp4.toString(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                this.encoder = enc;
                this.decoder = dec;
                this.inputSurface = surf;
                this.muxer = mux;
            } catch (Exception e) {
                if (dec != null) try { dec.stop(); dec.release(); } catch (Exception ignored) {}
                if (enc != null) try { enc.stop(); enc.release(); } catch (Exception ignored) {}
                if (surf != null) try { surf.release(); } catch (Exception ignored) {}
                if (mux != null) try { mux.release(); } catch (Exception ignored) {}
                throw new IOException("MediaCodec init failed for " + label + ": " + e.getMessage(), e);
            }
        }

        void feedFrame(byte[] data, long stamp, long fileOffset, long fileTotal) throws IOException {
            long ptsUs = Math.round((double) stamp * 1_000_000.0 * (double) info.scale / (double) info.rate);
            int offset = 0;
            // VP9 frames rarely exceed a single decoder input buffer, but loop safely in case of fragmentation.
            while (offset < data.length) {
                int inIdx = decoder.dequeueInputBuffer(TIMEOUT_US);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                    if (inBuf == null) throw new IOException("Null MediaCodec input buffer");
                    inBuf.clear();
                    int chunk = Math.min(data.length - offset, inBuf.remaining());
                    inBuf.put(data, offset, chunk);
                    decoder.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0);
                    offset += chunk;
                }
                drainDecoder(false);
                drainEncoder(false);
            }
            long now = System.currentTimeMillis();
            if (now - lastLogMs >= 2000L && fileTotal > 0) {
                lastLogMs = now;
                int pct = (int) Math.min(99L, (fileOffset * 100L) / fileTotal);
                GameModStore.log("INFO", "USM->MP4: " + label + " (" + pct + "%, " + decodedCount + "f)");
            }
        }

        void finish() throws IOException {
            // Queue EOS to decoder.
            for (int tries = 0; tries < 500; tries++) {
                int inIdx = decoder.dequeueInputBuffer(TIMEOUT_US);
                if (inIdx >= 0) {
                    decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    break;
                }
                drainDecoder(false);
                drainEncoder(false);
            }
            drainDecoder(true);
            encoder.signalEndOfInputStream();
            drainEncoder(true);
            if (!muxerStarted) throw new IOException("Encoder produced no output for " + label);
        }

        private void drainDecoder(boolean waitForEos) throws IOException {
            int emptyTries = 0;
            while (true) {
                int outIdx = decoder.dequeueOutputBuffer(decInfo, waitForEos ? TIMEOUT_US : 0);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!waitForEos) break;
                    drainEncoder(false);
                    if (++emptyTries > 1500) throw new IOException("Timed out waiting for VP9 decoder EOS");
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // Surface-to-surface handles format automatically.
                } else if (outIdx >= 0) {
                    emptyTries = 0;
                    boolean eos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    boolean render = decInfo.size > 0;
                    decoder.releaseOutputBuffer(outIdx, render);
                    if (render) decodedCount++;
                    drainEncoder(false);
                    if (eos) break;
                }
            }
        }

        private void drainEncoder(boolean waitForEos) throws IOException {
            int emptyTries = 0;
            while (true) {
                int outIdx = encoder.dequeueOutputBuffer(encInfo, waitForEos ? TIMEOUT_US : 0);
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!waitForEos) break;
                    if (++emptyTries > 1500) throw new IOException("Timed out waiting for H.264 encoder EOS");
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (muxerStarted) throw new IOException("Encoder format changed twice");
                    trackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                } else if (outIdx >= 0) {
                    emptyTries = 0;
                    ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                    boolean config = (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (outBuf != null && !config && encInfo.size > 0) {
                        if (!muxerStarted) throw new IOException("Muxer not started before encoded frame");
                        outBuf.position(encInfo.offset);
                        outBuf.limit(encInfo.offset + encInfo.size);
                        muxer.writeSampleData(trackIndex, outBuf, encInfo);
                    }
                    encoder.releaseOutputBuffer(outIdx, false);
                    if (eos) break;
                }
            }
        }

        void release() {
            try { decoder.stop(); } catch (Exception ignored) {}
            try { decoder.release(); } catch (Exception ignored) {}
            try { encoder.stop(); } catch (Exception ignored) {}
            try { encoder.release(); } catch (Exception ignored) {}
            try { inputSurface.release(); } catch (Exception ignored) {}
            try { if (muxerStarted) muxer.stop(); } catch (Exception ignored) {}
            try { muxer.release(); } catch (Exception ignored) {}
        }
    }
}
