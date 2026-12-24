/*
 *
 *  * Copyright(c) Live2D Inc. All rights reserved.
 *  *
 *  * Use of this source code is governed by the Live2D Open Software license
 *  * that can be found at http://live2d.com/eula/live2d-open-software-license-agreement_en.html.
 *
 */

package com.live2d.demo.full;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;

import com.live2d.sdk.cubism.framework.motion.IParameterProvider;

/**
 * A WAV file handler.
 * Parses a WAV file (linear PCM only) and provides RMS values for lip sync.
 * Also plays back the loaded audio, but playback only supports 16-bit mono PCM.
 */
public class LAppWavFileHandler implements IParameterProvider {
    /**
     * Information about the loaded WAV file.
     */
    public static class WavFileInfo {
        /**
         * File name
         */
        public String fileName = "";
        /**
         * Number of channels
         */
        public int numberOfChannels;
        /**
         * Bits per sample
         */
        public int bitsPerSample;
        /**
         * Sampling rate
         */
        public int samplingRate;
        /**
         * Total number of samples per channel
         */
        public int samplesPerChannel;
        /**
         * Average data rate
         */
        public int avgBytesPerSec;
        /**
         * Block size
         */
        public int blockAlign;
    }

    /**
     * Returns a 1-sample value normalized to the range -1 to 1 from the PCM byte data of the specified bit depth.
     *
     * @param bitsPerSample the bit depth
     * @param data the PCM data to normalize
     * @param dataSize the size of the PCM data to normalize
     * @return the normalized PCM sample
     */
    public static float normalizePcmSample(int bitsPerSample, byte[] data, int dataSize) {
        int pcm32;

        // 32ビット幅に拡張してから-1〜1の範囲に丸める
        switch (bitsPerSample) {
            case 8:
                if (dataSize >= 1) {
                    final int ret = data[0] & 0xFF;
                    pcm32 = ret - 128;
                    pcm32 <<= 24;
                } else {
                    pcm32 = 0;
                }
                break;
            case 16:
                if (dataSize >= 2) {
                    final int ret = ((data[1] & 0xFF) << 8) | (data[0] & 0xFF);
                    pcm32 = ret << 16;
                } else {
                    pcm32 = 0;
                }
                break;
            case 24:
                if (dataSize >= 3) {
                    final int ret = ((data[2] & 0xFF) << 16) | ((data[1] & 0xFF) << 8) | (data[0] & 0xFF);
                    pcm32 = ret << 8;
                } else {
                    pcm32 = 0;
                }
                break;
            case 32:
                if (dataSize >= 4) {
                    pcm32 = ((data[3] & 0xFF) << 24) | ((data[2] & 0xFF) << 16) | ((data[1] & 0xFF) << 8) | (data[0] & 0xFF);
                } else {
                    pcm32 = 0;
                }
                break;
            default:
                // 対応していないビット幅
                pcm32 = 0;
                break;
        }

        return (float) pcm32 / MAX_PCM_VALUE;
    }

    /**
     * Updates the internal state.
     * Lip sync updates require elapsed time, so use {@code update(float deltaTimeSeconds)} instead.
     * This method does nothing and always returns false.
     */
    @Override
    public boolean update() {
        return false;
    }

    /**
     * Updates the internal state of the WAV file handler.
     *
     * @param deltaTimeSeconds the delta time in seconds
     * @return true if the state was updated
     */
    @Override
    public boolean update(float deltaTimeSeconds) {
        int goalOffset;
        float rms;

        // データロード前/ファイル末尾に達した場合は更新しない
        if ((pcmData == null)
            || (sampleOffset >= wavFileInfo.samplesPerChannel)) {
            lastRms = 0.0f;
            return false;
        }

        // 経過時間後の状態を保持
        userTimeSeconds += deltaTimeSeconds;
        goalOffset = (int) (userTimeSeconds * wavFileInfo.samplingRate);
        if (goalOffset > wavFileInfo.samplesPerChannel) {
            goalOffset = wavFileInfo.samplesPerChannel;
        }

        // RMS計測
        // RMS計算時にNaNになるのを防ぐため、offsetが進んでいるときのみ更新する。
        if (goalOffset > sampleOffset) {
            rms = 0.0f;
            for (int channelCount = 0; channelCount < wavFileInfo.numberOfChannels; channelCount++) {
                for (int sampleCount = sampleOffset; sampleCount < goalOffset; sampleCount++) {
                    float pcm = pcmData[channelCount][sampleCount];
                    rms += pcm * pcm;
                }
            }
            rms = (float) Math.sqrt(rms / (wavFileInfo.numberOfChannels * (goalOffset - sampleOffset)));

            lastRms = rms;
            sampleOffset = goalOffset;
        }
        return true;
    }

    @Override
    public float getParameter() {
        return getRms();
    }

    /**
     * Starts loading the WAV file specified by the argument.
     *
     * <p>If loading succeeds, the lip sync analysis state is switched to the new file
     * regardless of whether audio playback starts. Audio playback starts only if the
     * WAV file is 16-bit mono PCM; if a playback is in progress, it is interrupted and
     * switched to the new one.
     *
     * <p>If loading fails, lip sync analysis stops and any in-progress playback is also stopped.
     *
     * <p>This method directly modifies the lip sync analysis state, so it must be called
     * from the same thread as {@code update(float deltaTimeSeconds)} (the GL thread).
     *
     * @param filePath the path to the WAV file
     */
    public void start(final String filePath) {
        // 前回の再生を停止する。
        currentPlaybackThread = null;

        if (!loadWavFile(filePath)) {
            return;
        }

        // サンプル参照位置を初期化
        sampleOffset = 0;
        userTimeSeconds = 0.0f;

        // RMS値をリセット
        lastRms = 0.0f;

        // このサンプル実装は16bit PCM専用のAudioTrack設定を使っているため、それ以外のビット深度では再生しない
        if (wavFileInfo.bitsPerSample != 16) {
            return;
        }

        // このサンプル実装はモノラル専用のAudioTrack設定を使っているため、それ以外のチャンネル数では再生しない
        if (wavFileInfo.numberOfChannels != 1) {
            return;
        }

        // 次回のstart()呼び出しでrawDataやsamplingRateが書き換わっても、
        // この再生には影響しないようローカル変数に固定する
        final byte[] pcmBytes = rawData;
        final int samplingRate = wavFileInfo.samplingRate;

        // 別スレッドで音声を再生する。
        Thread newThread = new Thread(new Runnable() {
            @Override
            public void run() {
                playWavFile(pcmBytes, samplingRate);
            }
        });

        currentPlaybackThread = newThread;
        newThread.start();
    }

    /**
     * Returns the last computed RMS value.
     *
     * @return the RMS value
     */
    public float getRms() {
        return lastRms;
    }

    /**
     * Returns the WAV file information.
     *
     * @return the file information
     */
    public WavFileInfo getWavFileInfo() {
        return wavFileInfo;
    }

    /**
     * Returns the raw data before normalization.
     *
     * @return the raw data
     */
    public byte[] getRawData() {
        return rawData;
    }

    /**
     * Returns the size of the raw data before normalization.
     *
     * @return the size of the raw data
     */
    public long getRawDataSize() {
        return rawDataSize;
    }

    /**
     * Returns the normalized PCM data.
     * Returns a 1-dimensional array with samples grouped consecutively and channels interleaved
     * within each sample (e.g. for stereo: [sample0-ch0, sample0-ch1, sample1-ch0, sample1-ch1, ...]).
     *
     * @return the normalized PCM data
     */
    public float[] getPcmData() {
        if (pcmData == null) {
            return new float[0];
        }
        float[] buffer = new float[wavFileInfo.samplesPerChannel * wavFileInfo.numberOfChannels];
        int index = 0;
        for (int sampleCount = 0; sampleCount < wavFileInfo.samplesPerChannel; sampleCount++) {
            for (int channelCount = 0; channelCount < wavFileInfo.numberOfChannels; channelCount++) {
                buffer[index++] = pcmData[channelCount][sampleCount];
            }
        }
        return buffer;
    }

    /**
     * Copies the normalized PCM data of the channel specified by the argument into {@code dst}.
     *
     * @param dst the destination to store the data
     * @param useChannel the channel to use
     */
    public void getPcmDataChannel(float[] dst, int useChannel) {
        System.arraycopy(
            pcmData[useChannel],
            0,
            dst,
            0,
            wavFileInfo.samplesPerChannel
        );
    }

    /**
     * Loads the WAV file.
     *
     * @param filePath the path to the WAV file
     * @return true if the loading succeeded
     */
    private boolean loadWavFile(String filePath) {
        boolean ret;

        // 既にwavファイルロード済みならば領域開放
        pcmData = null;
        rawData = null;
        rawDataSize = 0;

        // ファイルロード
        byteReader.fileByte = LAppPal.loadFileAsBytes(filePath);    // ロード失敗時はfileByteが空配列となる
        byteReader.fileSize = byteReader.fileByte.length;
        byteReader.readOffset = 0;

        // ファイルロードに失敗しているか、先頭のシグネチャ"RIFF"を入れるサイズもない場合は失敗
        if (byteReader.fileSize < 4) {
            return false;
        }

        // ファイル名
        wavFileInfo.fileName = filePath;

        do {
            // シグネチャ "RIFF"
            if (!byteReader.getCheckSignature("RIFF")) {
                ret = false;
                break;
            }

            // ファイルサイズ-8（読み飛ばし）
            byteReader.get32LittleEndian();

            // シグネチャ "WAVE"
            if (!byteReader.getCheckSignature("WAVE")) {
                ret = false;
                break;
            }

            // シグネチャ "fmt "
            if (!byteReader.getCheckSignature("fmt ")) {
                ret = false;
                break;
            }

            // fmtチャンクサイズ
            final int fmtChunkSize = byteReader.get32LittleEndian();

            // フォーマットIDは1（リニアPCM）以外受け付けない
            if (byteReader.get16LittleEndian() != 1) {
                ret = false;
                break;
            }

            // チャンネル数
            wavFileInfo.numberOfChannels = byteReader.get16LittleEndian();
            // サンプリングレート
            wavFileInfo.samplingRate = byteReader.get32LittleEndian();
            // 平均データ速度
            wavFileInfo.avgBytesPerSec = byteReader.get32LittleEndian();
            // ブロックサイズ
            wavFileInfo.blockAlign = byteReader.get16LittleEndian();
            // 量子化ビット数
            wavFileInfo.bitsPerSample = byteReader.get16LittleEndian();

            // チャンネル数・ビット数が不正な場合は失敗（0除算例外を防止）
            if (wavFileInfo.numberOfChannels <= 0 || wavFileInfo.bitsPerSample <= 0) {
                ret = false;
                break;
            }

            // fmtチャンクの拡張部分の読み飛ばし
            if (fmtChunkSize > 16) {
                byteReader.readOffset += (fmtChunkSize - 16);
            }

            // "data"チャンクが出現するまで読み飛ばし
            while (!(byteReader.getCheckSignature("data"))
                && (byteReader.readOffset < byteReader.fileSize)) {
                byteReader.readOffset += byteReader.get32LittleEndian();
            }

            // ファイル内に"data"チャンクが出現しなかった
            if (byteReader.readOffset >= byteReader.fileSize) {
                ret = false;
                break;
            }

            // サンプル数
            {
                final int dataChunkSize = byteReader.get32LittleEndian();
                wavFileInfo.samplesPerChannel = (dataChunkSize * 8) / (wavFileInfo.bitsPerSample * wavFileInfo.numberOfChannels);
            }

            // 領域確保
            rawDataSize = (long) wavFileInfo.blockAlign * wavFileInfo.samplesPerChannel;
            rawData = new byte[(int) rawDataSize];
            pcmData = new float[wavFileInfo.numberOfChannels][wavFileInfo.samplesPerChannel];

            // 波形データ取得
            int rawPos = 0;
            for (int sampleCount = 0; sampleCount < wavFileInfo.samplesPerChannel; sampleCount++) {
                for (int channelCount = 0; channelCount < wavFileInfo.numberOfChannels; channelCount++) {
                    // 正規化前
                    for (int byteCount = 0; byteCount < wavFileInfo.bitsPerSample / 8; byteCount++) {
                        rawData[rawPos++] = byteReader.fileByte[byteReader.readOffset + byteCount];
                    }
                    // 正規化後
                    pcmData[channelCount][sampleCount] = getPcmSample();
                }
            }

            ret = true;

        } while (false);

        // ファイル開放
        byteReader.fileByte = null;
        byteReader.fileSize = 0;

        return ret;
    }

    /**
     * Returns 1 sample in the range -1 to 1.
     *
     * @return the normalized sample
     */
    private float getPcmSample() {
        int pcm32;

        // 32ビット幅に拡張してから-1～1の範囲に丸める
        switch (wavFileInfo.bitsPerSample) {
            case 8:
                pcm32 = byteReader.get8() - 128;
                pcm32 <<= 24;
                break;
            case 16:
                pcm32 = byteReader.get16LittleEndian() << 16;
                break;
            case 24:
                pcm32 = byteReader.get24LittleEndian() << 8;
                break;
            default:
                // 対応していないビット幅
                pcm32 = 0;
                break;
        }

        return (float) pcm32 / MAX_PCM_VALUE;
    }

    /**
     * Plays the WAV file.
     * If a new playback has started (that is, currentPlaybackThread has been replaced),
     * this playback is interrupted.
     *
     * @param pcmBytes the raw PCM byte array to play, as loaded by {@code loadWavFile(String)}
     * @param samplingRate the sampling rate of {@code pcmBytes}
     */
    private void playWavFile(byte[] pcmBytes, int samplingRate) {
        // 対応していないAPI(API24未満)の場合は音声再生を行わない。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }

        int bufferSize = AudioTrack.getMinBufferSize(
            samplingRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        );

        AudioTrack audioTrack = null;
        try {
            audioTrack = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(samplingRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(bufferSize)
                .build();
            audioTrack.play();

            // 再生の中断に反応できるよう、チャンク単位で書き込む
            int written = 0;
            while (written < pcmBytes.length) {
                // 新しい再生が始まっていたら、この再生を中断する
                if (Thread.currentThread() != currentPlaybackThread) {
                    break;
                }

                // bufferSize分ずつ書き込む（アンダーラン防止のためのAudioTrack内部バッファに合わせている）
                // 残りが少ない最後のチャンクだけ、配列範囲外を防ぐため少なめにする
                int chunkSize = Math.min(bufferSize, pcmBytes.length - written);
                int result = audioTrack.write(pcmBytes, written, chunkSize);

                // 書き込みに失敗した場合は中断する
                if (result <= 0) {
                    break;
                }

                written += result;
            }

            // NOTE:
            //  内部バッファに残ったPCMデータの再生完了を待つ。
            //  このあとの後片付け処理（finallyブロック）では、stop()がバッファ内の残りを鳴らし切ってから
            //  止まる仕様だが、直後のrelease()はその猶予を待たず即座に破棄するため、
            //  ここで待たないと末尾のフレームが再生されないまま失われる
            // 新しい再生が始まっていたら、このループもスキップして次の再生に切り替える
            int totalFrames = written / BYTES_PER_FRAME_16BIT_MONO; // byte→frame変換
            while (Thread.currentThread() == currentPlaybackThread
                && audioTrack.getPlaybackHeadPosition() < totalFrames) {
                try {
                    // シンプルさを優先して単純に待機する（音声再生は別スレッドのため他の処理への影響はない）
                    Thread.sleep(PLAYBACK_COMPLETION_POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (Exception e) {
            // AudioTrackの生成失敗、play()のIllegalStateException、write中の例外などを確実に捕捉する。
            // 例外が上位層に投げられてアプリがクラッシュすることを防ぐ。
            e.printStackTrace();
        } finally {
            // この再生が所有するAudioTrackを解放する
            if (audioTrack != null) {
                try {
                    audioTrack.stop();
                } catch (IllegalStateException e) {
                    // 通常例外は出ないはずだが、万が一に備えてcatchとロギングだけおこなう。
                    e.printStackTrace();
                }
                audioTrack.release();
            }
        }
    }

    /**
     * A byte reader.
     */
    private static class ByteReader {
        /**
         * Reads 8 bits.
         *
         * @return the 8-bit value read
         */
        public int get8() {
            final int ret = fileByte[readOffset] & 0xFF;
            readOffset++;
            return ret;
        }

        /**
         * Reads 16 bits (little endian).
         *
         * @return the 16-bit value read
         */
        public int get16LittleEndian() {
            final int ret = ((fileByte[readOffset + 1] & 0xFF) << 8) | (fileByte[readOffset] & 0xFF);
            readOffset += 2;
            return ret;
        }

        /**
         * Reads 24 bits (little endian).
         *
         * @return the 24-bit value read (set in the lower 24 bits)
         */
        public int get24LittleEndian() {
            final int ret =
                ((fileByte[readOffset + 2] & 0xFF) << 16) | ((fileByte[readOffset + 1] & 0xFF) << 8)
                    | (fileByte[readOffset] & 0xFF);
            readOffset += 3;
            return ret;
        }

        /**
         * Reads 32 bits (little endian).
         *
         * @return the 32-bit value read
         */
        public int get32LittleEndian() {
            final int ret =
                ((fileByte[readOffset + 3] & 0xFF) << 24) | ((fileByte[readOffset + 2] & 0xFF) << 16)
                    | ((fileByte[readOffset + 1] & 0xFF) << 8) | (fileByte[readOffset] & 0xFF);
            readOffset += 4;
            return ret;
        }

        /**
         * Reads the signature and checks it against the reference string.
         *
         * @param reference the signature string to check against
         * @return true if it matches
         */
        public boolean getCheckSignature(String reference) {
            char[] getSignature = new char[4];
            if (reference.length() != 4) {
                return false;
            }
            for (int signatureOffset = 0; signatureOffset < 4; signatureOffset++) {
                getSignature[signatureOffset] = (char) get8();
            }
            return (getSignature[0] == reference.charAt(0)) && (getSignature[1] == reference.charAt(1))
                && (getSignature[2] == reference.charAt(2)) && (getSignature[3] == reference.charAt(3));
        }

        /**
         * The byte array of the loaded file
         */
        public byte[] fileByte;
        /**
         * File size
         */
        public int fileSize;
        /**
         * File read position
         */
        public int readOffset;
    }

    /**
     * Maximum value of a signed 32-bit integer, used as the normalization base
     */
    private static final float MAX_PCM_VALUE = 2147483647.0f;

    /**
     * Poll interval in milliseconds for waiting until AudioTrack playback completes
     */
    private static final long PLAYBACK_COMPLETION_POLL_INTERVAL_MS = 10;

    /**
     * Bytes per frame for the 16-bit mono PCM format this sample plays back.
     * If playback ever supports other formats (stereo, other bit depths), this must be
     * recalculated from the actual format instead of using this fixed value.
     */
    private static final int BYTES_PER_FRAME_16BIT_MONO = 2;

    /**
     * Information about the loaded WAV file
     */
    private final WavFileInfo wavFileInfo = new WavFileInfo();

    /**
     * The byte reader
     */
    private final ByteReader byteReader = new ByteReader();

    /**
     * The byte array before normalization
     */
    private byte[] rawData;

    /**
     * The size of the byte array before normalization
     */
    private long rawDataSize;

    /**
     * The audio data array expressed in the range -1 to 1
     */
    private float[][] pcmData;

    /**
     * Sample read position
     */
    private int sampleOffset;

    /**
     * The last measured RMS value
     */
    private float lastRms;

    /**
     * The accumulated delta time in seconds
     */
    private float userTimeSeconds;

    /**
     * A reference to the current audio playback thread.
     *
     * <p>If start() succeeds in starting playback, this is replaced with the new thread;
     * otherwise (load failure or unsupported format) it becomes null. The playback loop
     * checks whether its own thread still matches this reference, and exits (ending this
     * playback) if it does not.
     *
     * <p>Declared volatile because without it, the background playback thread may never
     * observe a write from start() (the GL thread), so this check above may silently fail
     * to catch the change, and the old and new audio can overlap.
     */
    private volatile Thread currentPlaybackThread;
}
