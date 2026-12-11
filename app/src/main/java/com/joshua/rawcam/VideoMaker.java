package com.joshua.rawcam;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/**
 * DNG frames to a video, directly on the phone. Every frame is developed with the same LibRaw recipe as the Termux command
 * (dcraw_emu -4 -W +M -j -c 0 -q 11 -o 1 -w), turned into BT.709 limited-range 10-bit 4:2:0 and encoded as 10-bit HEVC
 * (all frames are key frames). The phone's hardware encoder is lossy, so this is not bit-exact with x265 lossless.
 */
final class VideoMaker {
    interface Progress { void update(int done, int total); }

    private static final String HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;

    private static final class Sample {
        final byte[] data; final MediaCodec.BufferInfo info;
        Sample(byte[] d, MediaCodec.BufferInfo i) { data = d; info = i; }
    }

    private MediaMuxer muxer;
    private int videoTrack = -1, audioTrack = -1;
    private boolean started;
    private MediaFormat audioFormat;
    private final ArrayList<Sample> audioSamples = new ArrayList<>();

    /** Returns null on success, otherwise a short message. */
    static String make(File[] frames, int[] slots, int fps, File wav, int wavBits, int wavRate, int wavCh, long audioOffsetUs,
                       File out, int userBlack, int userSat, Progress progress) {
        return new VideoMaker().run(frames, slots, fps, wav, wavBits, wavRate, wavCh, audioOffsetUs, out, userBlack, userSat, progress);
    }

    private String run(File[] frames, int[] slots, int fps, File wav, int wavBits, int wavRate, int wavCh, long audioOffsetUs,
                       File out, int userBlack, int userSat, Progress progress) {
        if (Build.VERSION.SDK_INT < 33) return "10-bit video needs Android 13 or newer";
        if (frames.length == 0) return "no frames";
        MediaCodec codec = null;
        try {
            if (wav != null && wav.length() > 44) {
                try { encodeAudio(wav, wavBits, wavRate, wavCh, audioOffsetUs); } catch (Exception e) { audioSamples.clear(); audioFormat = null; }
            }
            int[] size = new int[2];
            byte[] first = read(frames[0]);
            String err = Raw.develop(first, userBlack, userSat, size);
            if (err != null) return err;
            final int w = size[0], h = size[1];

            MediaFormat f = MediaFormat.createVideoFormat(HEVC, w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, 54);   // COLOR_FormatYUVP010
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0);
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 40_000_000);
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            String name = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(f);
            if (name == null) return "This phone has no 10-bit HEVC encoder for " + w + "x" + h;
            codec = MediaCodec.createByCodecName(name);
            MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(HEVC);
            int top = caps.getVideoCapabilities().getBitrateRange().getUpper();
            long want = Math.min((long) top, Math.max(40_000_000L, (long) w * h * fps * 2L));
            f.setInteger(MediaFormat.KEY_BIT_RATE, (int) want);
            MediaCodecInfo.EncoderCapabilities enc = caps.getEncoderCapabilities();
            if (enc != null && enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ)) {
                f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ);
                f.setInteger(MediaFormat.KEY_QUALITY, enc.getQualityRange().getUpper());
            } else if (enc != null && enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            }
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (int i = 0; i < frames.length; i++) {
                if (i > 0) {
                    err = Raw.develop(read(frames[i]), userBlack, userSat, size);
                    if (err != null) return "frame " + slots[i] + ": " + err;
                    if (size[0] != w || size[1] != h) return "frame " + slots[i] + " has a different size";
                }
                int idx;
                while ((idx = codec.dequeueInputBuffer(20_000)) < 0) drain(codec, info, false);
                Image img = codec.getInputImage(idx);
                if (img == null) return "The encoder gives no input image";
                Image.Plane[] p = img.getPlanes();
                err = Raw.pack(p[0].getBuffer(), p[0].getRowStride(), p[0].getPixelStride(),
                        p[1].getBuffer(), p[1].getRowStride(), p[1].getPixelStride(),
                        p[2].getBuffer(), p[2].getRowStride(), p[2].getPixelStride());
                img.close();
                if (err != null) return err;
                long pts = slots[i] * 1_000_000L / fps;
                codec.queueInputBuffer(idx, 0, codec.getInputBuffer(idx).capacity(), pts, 0);
                drain(codec, info, false);
                if (progress != null) progress.update(i + 1, frames.length);
            }
            int idx;
            while ((idx = codec.dequeueInputBuffer(20_000)) < 0) drain(codec, info, false);
            codec.queueInputBuffer(idx, 0, 0, slots[slots.length - 1] * 1_000_000L / fps + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            while (!drain(codec, info, true)) { }
            if (started) muxer.stop();
            return started ? null : "The encoder produced no video";
        } catch (Exception | OutOfMemoryError e) {
            return e.getMessage() == null ? e.toString() : e.getMessage();
        } finally {
            Raw.release();
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) { }
            try { if (muxer != null) muxer.release(); } catch (Exception ignored) { }
        }
    }

    /** Takes what the encoder has finished. Returns true once the end of the stream came out. */
    private boolean drain(MediaCodec codec, MediaCodec.BufferInfo info, boolean wait) {
        while (true) {
            int o = codec.dequeueOutputBuffer(info, wait ? 20_000 : 0);
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) return false;
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                videoTrack = muxer.addTrack(codec.getOutputFormat());
                if (audioFormat != null) audioTrack = muxer.addTrack(audioFormat);
                muxer.start();
                started = true;
                for (Sample s : audioSamples) muxer.writeSampleData(audioTrack, ByteBuffer.wrap(s.data), s.info);
                audioSamples.clear();
            } else if (o >= 0) {
                ByteBuffer b = codec.getOutputBuffer(o);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                if (info.size > 0 && started && b != null) {
                    b.position(info.offset);
                    b.limit(info.offset + info.size);
                    muxer.writeSampleData(videoTrack, b, info);
                }
                boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codec.releaseOutputBuffer(o, false);
                if (end) return true;
            }
        }
    }

    private static byte[] read(File f) throws java.io.IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n < 0) break;
                off += n;
            }
            return b;
        }
    }

    /** WAV to AAC (256 kbit/s per channel pair), kept in memory until the muxer can start. */
    private void encodeAudio(File wav, int bits, int rate, int ch, long offsetUs) throws Exception {
        MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch);
        af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        af.setInteger(MediaFormat.KEY_BIT_RATE, 128_000 * ch);
        af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 16);
        MediaCodec ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        try (RandomAccessFile in = new RandomAccessFile(wav, "r")) {
            ac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            ac.start();
            int bytesPer = bits / 8;
            long skip = offsetUs < 0 ? (-offsetUs * rate / 1_000_000L) * ch * bytesPer : 0;   // Audio that began before the first frame
            long lead = offsetUs > 0 ? offsetUs : 0;
            in.seek(44 + skip);
            byte[] raw = new byte[4096 * ch * bytesPer];
            long samples = 0;
            boolean inputDone = false, outputDone = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!outputDone) {
                if (!inputDone) {
                    int idx = ac.dequeueInputBuffer(10_000);
                    if (idx >= 0) {
                        int n = in.read(raw);
                        long pts = lead + samples * 1_000_000L / rate;
                        if (n <= 0) {
                            ac.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            n -= n % (ch * bytesPer);
                            ByteBuffer ib = ac.getInputBuffer(idx);
                            ib.clear();
                            int count = n / bytesPer;
                            for (int i = 0; i < count; i++) {
                                int o = i * bytesPer;
                                ib.put(raw[o + bytesPer - 2]).put(raw[o + bytesPer - 1]);   // Top 16 bits, little endian
                            }
                            ac.queueInputBuffer(idx, 0, count * 2, pts, 0);
                            samples += n / (ch * bytesPer);
                        }
                    }
                }
                int o = ac.dequeueOutputBuffer(info, 10_000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) audioFormat = ac.getOutputFormat();
                else if (o >= 0) {
                    ByteBuffer ob = ac.getOutputBuffer(o);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        byte[] d = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(d);
                        MediaCodec.BufferInfo copy = new MediaCodec.BufferInfo();
                        copy.set(0, info.size, info.presentationTimeUs, info.flags);
                        audioSamples.add(new Sample(d, copy));
                    }
                    outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    ac.releaseOutputBuffer(o, false);
                }
            }
        } finally {
            try { ac.stop(); } catch (Exception ignored) { }
            ac.release();
        }
    }
}
