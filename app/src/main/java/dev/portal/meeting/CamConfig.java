package dev.portal.meeting;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * Persistent configuration for Portal Meeting (0 root / 0 uid 0 required).
 * Uses Device 0 (Meta Smart Camera with AI tracking & hardware dewarp) with
 * real hardware H.264 + AAC streaming and optional TFLite Selfie Segmentation backgrounds.
 */
public final class CamConfig {
    private static final String PREFS = "portal_meeting_prefs";

    public static final String PROFILE_720P_HQ = "720p_hq";   // 1280x720 @ 30fps, 6 Mbps H.264, Q90 JPEG
    public static final String PROFILE_720P_STD = "720p_std"; // 1280x720 @ 30fps, 3.5 Mbps H.264, Q82 JPEG
    public static final String PROFILE_480P_LOW = "480p_low"; // 640x480 @ 30fps, 1.5 Mbps H.264, Q75 JPEG

    public static final String[] BG_IDS = new String[]{
            "off", "blur",
            "bg_01", "bg_02", "bg_03", "bg_04", "bg_05",
            "bg_06", "bg_07", "bg_08", "bg_09", "bg_10",
            "dyn_01", "dyn_02", "dyn_03", "dyn_04"
    };

    public static final String[] BG_LABELS = new String[]{
            "Off", "Blur",
            "Modern Office", "TV Studio", "Toy Story", "Incredibles", "Simpsons",
            "Office", "War Room", "Home Studio", "Up House", "TARDIS",
            "Neon Grid", "Aurora", "Bokeh Studio", "Studio Wave"
    };

    public static final int HTTP_PORT = 8080;
    public static final int RTSP_PORT = 8554;

    public String profile = PROFILE_720P_HQ;
    public String bgMode = "off";            // "off", "blur", or "bg_01".."bg_10"
    public boolean audioEnabled = true;      // Real Portal mic via AudioRecord (0 uid 0)
    public boolean audioUseVoiceComm = true; // true = VOICE_COMMUNICATION (hardware AEC), false = MIC (raw)
    public boolean alwaysOn = false;         // false = On-Demand (0% CPU & sleeps cleanly when idle)
    public String apiToken = "";             // 32-char per-device hex token for POST /api/config

    public boolean isBgEnabled() {
        return bgMode != null && !"off".equals(bgMode);
    }

    public static boolean isDynamicBg(String id) {
        return id != null && id.startsWith("dyn_");
    }

    public static boolean isValidBg(String id) {
        if (id == null) return false;
        for (String s : BG_IDS) {
            if (s.equals(id)) return true;
        }
        return false;
    }

    public String getBgLabel() {
        for (int i = 0; i < BG_IDS.length; i++) {
            if (BG_IDS[i].equals(bgMode)) return BG_LABELS[i];
        }
        return "Off";
    }

    public int getWidth() {
        return PROFILE_480P_LOW.equals(profile) ? 640 : 1280;
    }

    public int getHeight() {
        return PROFILE_480P_LOW.equals(profile) ? 480 : 720;
    }

    public int getJpegQuality() {
        if (PROFILE_720P_HQ.equals(profile)) return 90;
        if (PROFILE_480P_LOW.equals(profile)) return 75;
        return 82;
    }

    public int getBitrateKbps() {
        if (PROFILE_720P_HQ.equals(profile)) return 6000;
        if (PROFILE_480P_LOW.equals(profile)) return 1500;
        return 3500;
    }

    public int getEffectiveBitrateBps() {
        return getBitrateKbps() * 1000;
    }

    public String getProfileLabel() {
        if (PROFILE_720P_HQ.equals(profile)) return "720p AI HQ (6 Mbps)";
        if (PROFILE_480P_LOW.equals(profile)) return "480p AI Low-BW (1.5 Mbps)";
        return "720p AI Balanced (3.5 Mbps)";
    }

    public static CamConfig load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        CamConfig c = new CamConfig();
        c.profile = sp.getString("profile", PROFILE_720P_HQ);
        if (!PROFILE_720P_HQ.equals(c.profile)
                && !PROFILE_720P_STD.equals(c.profile)
                && !PROFILE_480P_LOW.equals(c.profile)) {
            c.profile = PROFILE_720P_HQ;
        }
        c.bgMode = sp.getString("bgMode", "off");
        if (!isValidBg(c.bgMode)) c.bgMode = "off";
        c.audioEnabled = sp.getBoolean("audioEnabled", true);
        c.audioUseVoiceComm = sp.getBoolean("audioUseVoiceComm", true);
        c.alwaysOn = sp.getBoolean("alwaysOn", false);
        c.apiToken = sp.getString("apiToken", "");
        if (c.apiToken == null || c.apiToken.length() < 16) {
            byte[] buf = new byte[16];
            new SecureRandom().nextBytes(buf);
            StringBuilder sb = new StringBuilder(32);
            for (byte b : buf) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            c.apiToken = sb.toString();
            sp.edit().putString("apiToken", c.apiToken).apply();
        }
        return c;
    }

    public void save(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("profile", profile)
                .putString("bgMode", isValidBg(bgMode) ? bgMode : "off")
                .putBoolean("audioEnabled", audioEnabled)
                .putBoolean("audioUseVoiceComm", audioUseVoiceComm)
                .putBoolean("alwaysOn", alwaysOn)
                .putString("apiToken", apiToken)
                .apply();
    }

    public CamConfig copy() {
        CamConfig c = new CamConfig();
        c.profile = profile;
        c.bgMode = bgMode;
        c.audioEnabled = audioEnabled;
        c.audioUseVoiceComm = audioUseVoiceComm;
        c.alwaysOn = alwaysOn;
        c.apiToken = apiToken;
        return c;
    }
}
