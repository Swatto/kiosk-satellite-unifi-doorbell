// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import android.media.AudioFormat;
import android.media.MediaRecorder;
import java.util.*;
import org.json.JSONObject;

/** No Android capture, device, network or audio recording. */
final class TalkCaptureTest {
    static void run() throws Exception {
        Map<String, Object> values = new HashMap<>();
        CoreTest.check(new Settings(values).talkMicSource.equals(Settings.TALK_VOICE), "Missing legacy microphone setting keeps voice communication");
        values.put("talkMicSource", Settings.TALK_RAW);
        Settings raw = new Settings(values);
        CoreTest.check(raw.talkMicSource.equals(Settings.TALK_RAW) && !raw.talkEnabled, "Raw choice does not activate or enable Talk");
        for (int api : new int[] {26, 28, 29, 30, 35}) {
            CoreTest.check(Talkback.captureSource(Settings.TALK_VOICE, api) == MediaRecorder.AudioSource.VOICE_COMMUNICATION, "Legacy source remains compatible");
            if (api < 30) CoreTest.rejects(() -> Talkback.captureSource(raw.talkMicSource, api), "Raw capture requires explicit private capture API");
            else CoreTest.check(Talkback.captureSource(raw.talkMicSource, api) == MediaRecorder.AudioSource.MIC, "Explicit raw uses MIC rather than call path");
        }
        values.put("talkMicSource", "unsupported"); CoreTest.rejects(() -> new Settings(values), "Unsupported microphone mode");
        values.put("talkMicSource", 1); CoreTest.rejects(() -> new Settings(values), "Non-string microphone mode");
        CoreTest.rejects(() -> Talkback.captureSource("unsupported", 35), "No capture fallback on invalid source");
        for (int rate : new int[] {8000, 16000, 48000}) {
            Talkback.requirePcmFormat(rate, rate, 1, AudioFormat.ENCODING_PCM_16BIT);
            CoreTest.rejects(() -> Talkback.requirePcmFormat(rate, rate + 1, 1, AudioFormat.ENCODING_PCM_16BIT), "Mismatched microphone rate");
            CoreTest.rejects(() -> Talkback.requirePcmFormat(rate, rate, 2, AudioFormat.ENCODING_PCM_16BIT), "Mismatched channels");
            CoreTest.rejects(() -> Talkback.requirePcmFormat(rate, rate, 1, AudioFormat.ENCODING_PCM_FLOAT), "Mismatched sample encoding");
            int frameBytes = rate / 50 * 2;
            CoreTest.check(Talkback.sampleTimeUs(Talkback.pcmSamples(frameBytes, frameBytes), rate) == 20000, "20ms of actual mono PCM samples drives encoder timestamp");
            CoreTest.rejects(() -> Talkback.pcmSamples(frameBytes - 1, frameBytes), "Odd PCM read rejected");
            CoreTest.rejects(() -> Talkback.pcmSamples(frameBytes + 2, frameBytes), "Oversized PCM read rejected");
        }
        CoreTest.rejects(() -> Talkback.pcmSamples(-3, 640), "Negative capture result rejected");
        CoreTest.check(Talkback.pcmSamples(0, 640) == 0, "Empty nonblocking read advances no samples");
        long micros = Talkback.sampleTimeUs(Talkback.pcmSamples(640, 640), 16000);
        byte[] fixture = {1, 2, 3}; // Synthetic encoded payload only; no real speech.
        TalkSession aac = new TalkSession(new JSONObject().put("codec", "aac").put("samplingRate", 16000).put("url", "udp://example.invalid:5000"));
        byte[] adts = aac.packet(fixture, 1, micros, 1, 16000);
        CoreTest.check(((adts[2] >>> 2) & 15) == 8 && (adts[3] & 0xC0) == 0x40 && Arrays.equals(Arrays.copyOfRange(adts, 7, adts.length), fixture), "AAC ADTS keeps actual capture rate, mono channel setting and encoded payload");
        TalkSession opus = new TalkSession(new JSONObject().put("codec", "opus").put("samplingRate", 16000).put("url", "rtp://example.invalid:5000"));
        Protocol.Rtp rtp = new Protocol.Rtp(opus.packet(fixture, 1, micros, 1, 16000));
        CoreTest.check(rtp.timestamp == 960 && rtp.sequence == 1 && rtp.payloadType == 97, "Opus RTP maintains 48kHz clock for 16kHz mono capture");
    }
}
