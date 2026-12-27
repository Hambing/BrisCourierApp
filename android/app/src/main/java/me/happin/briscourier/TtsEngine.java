package me.happin.briscourier;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.TextUtils;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 原生语音播报（P2 / P3 / P1 共用）：
 * - TextToSpeech + 导航用途 AudioAttributes（可压低背景音乐），播报期间短暂申请 AudioFocus，播完释放
 * - 语言按页面的 lang 映射：zh-CN / zh-TW / en-AU，缺失数据时逐级回退系统默认
 * - 初始化是异步的：就绪前只保留最后一条待播文本，就绪后立即播
 */
public class TtsEngine {

    public interface Callback {
        void onDone(boolean ok);
    }

    private final Context appCtx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong seq = new AtomicLong(0);
    private final Map<String, Callback> callbacks = new ConcurrentHashMap<>();
    private TextToSpeech tts;
    private volatile boolean ready = false;
    private volatile boolean failed = false;
    private boolean shutdown = false;
    private String pendingText, pendingLang;
    private float pendingRate = 1f, pendingVolume = 1f;
    private Callback pendingCb;
    private int audioFocusStream = 0;

    public TtsEngine(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    public synchronized void init() {
        if (tts != null) return;
        shutdown = false;
        failed = false;
        try {
            tts = new TextToSpeech(appCtx, status -> main.post(() -> {
                if (shutdown) return;
                if (status != TextToSpeech.SUCCESS) {
                    failed = true;
                    flushPending(false);
                    return;
                }
                ready = true;
                try {
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
                } catch (Exception ignored) {
                }
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        finish(utteranceId, true);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        finish(utteranceId, false);
                    }

                    @Override
                    public void onError(String utteranceId, int errorCode) {
                        finish(utteranceId, false);
                    }
                });
                String t = pendingText, l = pendingLang;
                float r = pendingRate, v = pendingVolume;
                Callback cb = pendingCb;
                pendingText = null;
                pendingLang = null;
                pendingCb = null;
                if (t != null) speakInternal(t, l, r, v, cb);
            }));
        } catch (Exception e) {
            failed = true;
        }
    }

    private synchronized void flushPending(boolean ok) {
        Callback cb = pendingCb;
        pendingText = null;
        pendingLang = null;
        pendingCb = null;
        if (cb != null) cb.onDone(ok);
    }

    private void finish(String utteranceId, boolean ok) {
        Callback cb = callbacks.remove(utteranceId);
        abandonFocus();
        if (cb != null) cb.onDone(ok);
    }

    public void speak(String text, String lang, float rate, float volume, Callback cb) {
        if (TextUtils.isEmpty(text)) {
            if (cb != null) cb.onDone(false);
            return;
        }
        init();
        if (failed) {
            if (cb != null) cb.onDone(false);
            return;
        }
        if (!ready) {
            Callback old = pendingCb;
            pendingText = text;
            pendingLang = lang;
            pendingRate = rate <= 0 ? 1f : Math.min(2f, rate);
            pendingVolume = volume <= 0 ? 1f : Math.min(1f, volume);
            pendingCb = cb;
            if (old != null) old.onDone(false);
            return;
        }
        speakInternal(text, lang, rate, volume, cb);
    }

    private synchronized void speakInternal(String text, String lang, float rate, float volume, Callback cb) {
        if (shutdown || failed || tts == null) {
            if (cb != null) cb.onDone(false);
            return;
        }
        try {
            Locale locale = resolveLocale(lang);
            int r = tts.setLanguage(locale);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                locale = fallbackLocale(locale);
                tts.setLanguage(locale);
            }
            requestFocus();
            String id = "bris-" + seq.incrementAndGet();
            if (cb != null) callbacks.put(id, cb);
            tts.setSpeechRate(rate <= 0 ? 1f : Math.min(2f, rate));
            int res = tts.speak(text, TextToSpeech.QUEUE_ADD, null, id);
            if (res != TextToSpeech.SUCCESS) {
                callbacks.remove(id);
                abandonFocus();
                if (cb != null) cb.onDone(false);
            }
        } catch (Exception e) {
            abandonFocus();
            if (cb != null) cb.onDone(false);
        }
    }

    public void stop() {
        try {
            if (tts != null) tts.stop();
        } catch (Exception ignored) {
        }
        // 被 stop 打断的播报按「已结束」回调，避免页面 onend 永不触发卡住流程
        for (String id : callbacks.keySet()) {
            Callback cb = callbacks.remove(id);
            if (cb != null) cb.onDone(true);
        }
        abandonFocus();
    }

    public void shutdown() {
        shutdown = true;
        ready = false;
        for (String id : callbacks.keySet()) {
            Callback cb = callbacks.remove(id);
            if (cb != null) cb.onDone(false);
        }
        flushPending(false);
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
            }
        } catch (Exception ignored) {
        }
        tts = null;
        abandonFocus();
    }

    private static Locale resolveLocale(String lang) {
        String l = lang == null ? "" : lang.replace('_', '-').toLowerCase(Locale.US);
        if (l.startsWith("en-au")) return new Locale.Builder().setLanguage("en").setRegion("AU").build();
        if (l.startsWith("en-gb")) return Locale.UK;
        if (l.startsWith("en")) return Locale.US;
        if (l.startsWith("zh-tw") || l.startsWith("zh-hk") || l.startsWith("zh-hant") || l.startsWith("zh-mo")) {
            return Locale.TRADITIONAL_CHINESE;
        }
        if (l.startsWith("zh")) return Locale.SIMPLIFIED_CHINESE;
        return Locale.getDefault();
    }

    private static Locale fallbackLocale(Locale wanted) {
        String lang = wanted.getLanguage();
        if ("en".equals(lang)) {
            if (!"en".equals(wanted.getLanguage())) return Locale.US;
            if ("AU".equals(wanted.getCountry())) return Locale.UK;
            if ("GB".equals(wanted.getCountry())) return Locale.US;
            return Locale.getDefault();
        }
        if ("zh".equals(lang)) {
            if ("TW".equals(wanted.getCountry()) || "HK".equals(wanted.getCountry())) return Locale.SIMPLIFIED_CHINESE;
            return Locale.US;
        }
        return Locale.US;
    }

    @SuppressWarnings("deprecation")
    private void requestFocus() {
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
                AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build();
                am.requestAudioFocus(req);
                audioFocusStream = 2;
            } else {
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
                audioFocusStream = 1;
            }
        } catch (Exception ignored) {
        }
    }

    private void abandonFocus() {
        if (audioFocusStream == 0) return;
        int which = audioFocusStream;
        audioFocusStream = 0;
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (which == 2 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
                am.abandonAudioFocusRequest(new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs).build());
            } else if (which == 1) {
                am.abandonAudioFocus(null);
            }
        } catch (Exception ignored) {
        }
    }
}