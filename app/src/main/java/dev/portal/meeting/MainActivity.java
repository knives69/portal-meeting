package dev.portal.meeting;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Portal Meeting UI — Zero-copy Camera2 TextureView preview with glassmorphism controls
 * (3-layer frosted glass pills) and floating virtual-background picker (Blur + 10 backgrounds).
 */
public class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextureView textureView;
    private Surface previewSurface;

    private LinearLayout hudPanel;
    private HorizontalScrollView bgStripScroll;
    private final LinearLayout[] bgChips = new LinearLayout[CamConfig.BG_IDS.length];
    private final ImageView[] bgThumbs = new ImageView[CamConfig.BG_IDS.length];

    private TextView statusText;
    private TextView urlText;
    private Button btnProfile;
    private Button btnBg;
    private Button btnMic;
    private Button btnAec;
    private Button btnMode;

    private boolean hudVisible = true;
    private boolean bgPickerVisible = false;
    private boolean polling = false;
    private String currentProfile = CamConfig.PROFILE_720P_HQ;
    private String currentBg = "off";
    private boolean currentAec = true;
    private boolean currentAudio = true;
    private boolean currentAlwaysOn = false;

    private final Runnable statusPoller = new Runnable() {
        @Override
        public void run() {
            if (!polling) return;
            refreshHud();
            ui.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.CAMERA,
                    android.Manifest.permission.RECORD_AUDIO
            }, 1);
        } else {
            startCameraService();
        }

        buildUi();
        loadBgThumbnailsAsync();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        textureView = new TextureView(this);
        textureView.setSurfaceTextureListener(this);
        textureView.setOnClickListener(v -> {
            hudVisible = !hudVisible;
            if (!hudVisible) bgPickerVisible = false;
            if (bgStripScroll != null) bgStripScroll.setVisibility(bgPickerVisible ? View.VISIBLE : View.GONE);
            if (hudPanel != null) hudPanel.setVisibility(hudVisible ? View.VISIBLE : View.GONE);
        });
        root.addView(textureView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        hudPanel = new LinearLayout(this);
        hudPanel.setOrientation(LinearLayout.VERTICAL);
        hudPanel.setPadding(dp(24), dp(12), dp(24), dp(20));
        hudPanel.setBackgroundColor(Color.TRANSPARENT);

        // Floating glass background thumbnail strip (hidden until BG button tapped)
        bgStripScroll = new HorizontalScrollView(this);
        bgStripScroll.setHorizontalScrollBarEnabled(false);
        bgStripScroll.setVisibility(View.GONE);
        bgStripScroll.setPadding(0, 0, 0, dp(10));

        LinearLayout stripRow = new LinearLayout(this);
        stripRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < CamConfig.BG_IDS.length; i++) {
            final String bgId = CamConfig.BG_IDS[i];
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.VERTICAL);
            chip.setGravity(Gravity.CENTER_HORIZONTAL);
            chip.setPadding(dp(6), dp(6), dp(6), dp(6));
            chip.setFocusable(true);
            chip.setBackground(makeGlassChip(bgId.equals(currentBg)));
            chip.setOnClickListener(v -> {
                applyParam("bg", bgId);
                bgPickerVisible = false;
                bgStripScroll.setVisibility(View.GONE);
            });

            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            if ("off".equals(bgId)) {
                thumb.setBackgroundColor(0x55182030);
            } else if ("blur".equals(bgId)) {
                thumb.setBackgroundColor(0x660099BB);
            } else {
                thumb.setBackgroundColor(0x55101824);
            }
            chip.addView(thumb, new LinearLayout.LayoutParams(dp(96), dp(54)));

            TextView lbl = new TextView(this);
            lbl.setText(CamConfig.BG_LABELS[i]);
            lbl.setTextColor(Color.WHITE);
            lbl.setTextSize(11);
            lbl.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            lbl.setShadowLayer(4f, 0f, 1f, 0xCC000000);
            lbl.setPadding(0, dp(4), 0, 0);
            lbl.setGravity(Gravity.CENTER);
            chip.addView(lbl);

            bgChips[i] = chip;
            bgThumbs[i] = thumb;
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.leftMargin = dp(8);
            stripRow.addView(chip, clp);
        }
        bgStripScroll.addView(stripRow);
        hudPanel.addView(bgStripScroll);

        Typeface mediumTf = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        int textShadow = Color.argb(230, 0, 0, 0);

        statusText = new TextView(this);
        statusText.setText("Portal Meeting — Starting...");
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(14);
        statusText.setTypeface(mediumTf);
        statusText.setShadowLayer(8f, 0f, 2f, textShadow);
        hudPanel.addView(statusText);

        String ip = getIpAddress();
        urlText = new TextView(this);
        urlText.setText("RTSP: rtsp://" + ip + ":" + CamConfig.RTSP_PORT + "/stream   ·   HTTP: http://" + ip + ":" + CamConfig.HTTP_PORT + "/");
        urlText.setTextColor(Color.parseColor("#00E5FF"));
        urlText.setTextSize(12);
        urlText.setTypeface(mediumTf);
        urlText.setShadowLayer(8f, 0f, 2f, textShadow);
        urlText.setPadding(0, dp(3), 0, dp(12));
        hudPanel.addView(urlText);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        btnProfile = makeBtn("720p HQ", true, 0xFF00E5FF);
        btnProfile.setOnClickListener(v -> cycleProfile());
        row.addView(btnProfile, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        addHSpace(row, 10);

        btnBg = makeBtn("BG: Off", false, 0xFF00E5FF);
        btnBg.setOnClickListener(v -> {
            bgPickerVisible = !bgPickerVisible;
            bgStripScroll.setVisibility(bgPickerVisible ? View.VISIBLE : View.GONE);
        });
        row.addView(btnBg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f));
        addHSpace(row, 10);

        btnMic = makeBtn("Mic: ON", true, 0xFF34C759);
        btnMic.setOnClickListener(v -> toggleMic());
        row.addView(btnMic, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f));
        addHSpace(row, 10);

        btnAec = makeBtn("AEC: Call", true, 0xFF00E5FF);
        btnAec.setOnClickListener(v -> toggleAec());
        row.addView(btnAec, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f));
        addHSpace(row, 10);

        btnMode = makeBtn("On-Demand", false, 0xFF00E5FF);
        btnMode.setOnClickListener(v -> toggleMode());
        row.addView(btnMode, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.95f));

        hudPanel.addView(row);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        root.addView(hudPanel, lp);

        setContentView(root);
    }

    private void loadBgThumbnailsAsync() {
        new Thread(() -> {
            for (int i = 2; i < CamConfig.BG_IDS.length; i++) {
                final int idx = i;
                final String id = CamConfig.BG_IDS[i];
                if (CamConfig.isDynamicBg(id)) {
                    Bitmap bmp = createDynamicThumb(id);
                    if (bmp != null) {
                        ui.post(() -> {
                            if (bgThumbs[idx] != null) bgThumbs[idx].setImageBitmap(bmp);
                        });
                    }
                    continue;
                }
                String path = "backgrounds/" + id + ".jpg";
                try (InputStream is = getAssets().open(path)) {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = 4; // 320x180 crisp thumbnail, minimal RAM
                    Bitmap bmp = BitmapFactory.decodeStream(is, null, opts);
                    if (bmp != null) {
                        ui.post(() -> {
                            if (bgThumbs[idx] != null) bgThumbs[idx].setImageBitmap(bmp);
                        });
                    }
                } catch (Throwable ignored) {}
            }
        }, "bg-thumbs").start();
    }

    private static Bitmap createDynamicThumb(String id) {
        int w = 160, h = 90;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c = new android.graphics.Canvas(bmp);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        if ("dyn_01".equals(id)) {
            p.setShader(new android.graphics.LinearGradient(0, 0, 0, h, 0xFF1A0B3B, 0xFF3A0E5E, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(null);
            p.setColor(0xFFFF5E7E);
            c.drawCircle(w * 0.5f, h * 0.45f, 22f, p);
            p.setColor(0xFF00F0FF);
            p.setStrokeWidth(2f);
            c.drawLine(0, h * 0.58f, w, h * 0.58f, p);
            c.drawLine(0, h * 0.72f, w, h * 0.72f, p);
            c.drawLine(w * 0.25f, h * 0.58f, 0, h, p);
            c.drawLine(w * 0.75f, h * 0.58f, w, h, p);
        } else if ("dyn_02".equals(id)) {
            p.setShader(new android.graphics.LinearGradient(0, 0, w, h, 0xFF061026, 0xFF103B46, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(null);
            p.setColor(0x9910E8A0); c.drawRect(0, h * 0.28f, w, h * 0.44f, p);
            p.setColor(0x88A855F7); c.drawRect(0, h * 0.40f, w, h * 0.56f, p);
            p.setColor(0xFFFFFFFF);
            float[] pts = {22,16, 54,68, 86,20, 128,62, 142,18};
            for (int k = 0; k < pts.length; k += 2) c.drawCircle(pts[k], pts[k + 1], 1.6f, p);
        } else if ("dyn_03".equals(id)) {
            p.setShader(new android.graphics.LinearGradient(0, 0, w, h, 0xFF1B2432, 0xFF3E2D24, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(null);
            p.setColor(0x66FBBF24); c.drawCircle(w * 0.30f, h * 0.38f, 20f, p);
            p.setColor(0x55FB923C); c.drawCircle(w * 0.68f, h * 0.55f, 24f, p);
            p.setColor(0x66FDE68A); c.drawCircle(w * 0.52f, h * 0.28f, 13f, p);
        } else {
            p.setShader(new android.graphics.LinearGradient(0, 0, w, h, 0xFF0F213D, 0xFF2B588C, android.graphics.Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, p);
            p.setShader(null);
            p.setColor(0x557DD3FC); c.drawCircle(w * 0.3f, h * 0.6f, 45f, p);
            p.setColor(0x44BAE6FD); c.drawCircle(w * 0.75f, h * 0.35f, 40f, p);
        }
        return bmp;
    }

    private void cycleProfile() {
        String next;
        if (CamConfig.PROFILE_720P_HQ.equals(currentProfile)) {
            next = CamConfig.PROFILE_720P_STD;
        } else if (CamConfig.PROFILE_720P_STD.equals(currentProfile)) {
            next = CamConfig.PROFILE_480P_LOW;
        } else {
            next = CamConfig.PROFILE_720P_HQ;
        }
        applyParam("profile", next);
    }

    private void toggleAec() {
        applyParam("aec", String.valueOf(!currentAec));
    }

    private void toggleMic() {
        applyParam("audio", String.valueOf(!currentAudio));
    }

    private void toggleMode() {
        applyParam("alwaysOn", String.valueOf(!currentAlwaysOn));
    }

    private void applyParam(String key, String value) {
        CameraService svc = CameraService.getInstance();
        if (svc == null) return;
        Map<String, String> m = new HashMap<>();
        m.put(key, value);
        svc.applyConfigParams(m);
        refreshHud();
    }

    private void refreshHud() {
        CameraService svc = CameraService.getInstance();
        if (svc == null) return;
        try {
            JSONObject s = new JSONObject(svc.getStatusJson());
            currentProfile = s.optString("profile", CamConfig.PROFILE_720P_HQ);
            currentBg = s.optString("bgMode", "off");
            currentAec = s.optBoolean("audioAec", true);
            currentAudio = s.optBoolean("audioEnabled", true);
            currentAlwaysOn = s.optBoolean("alwaysOn", false);

            int fps = s.optInt("fps", 0);
            int rms = s.optInt("micRms", 0);
            int rtsp = s.optInt("rtspClients", 0);
            int http = s.optInt("httpClients", 0);
            boolean camOpen = s.optBoolean("cameraOpen", false);
            String label = s.optString("profileLabel", "");
            String bgLabel = s.optString("bgLabel", "Off");
            String err = s.optString("error", "");

            String line = (camOpen ? "● " : "○ ")
                    + label + " · " + s.optInt("width") + "x" + s.optInt("height")
                    + " · " + fps + " fps"
                    + (!"off".equals(currentBg) ? " · BG:" + bgLabel : "")
                    + " · Clients(RTSP:" + rtsp + " HTTP:" + http + ")"
                    + " · Mic RMS:" + rms
                    + (camOpen ? " · LIVE" : " · STANDBY");
            if (!err.isEmpty()) line += " · " + err;
            statusText.setText(line);

            btnProfile.setText(CamConfig.PROFILE_720P_HQ.equals(currentProfile)
                    ? "720p HQ" : (CamConfig.PROFILE_720P_STD.equals(currentProfile) ? "720p STD" : "480p LOW"));
            applyButtonStyle(btnProfile, true, 0xFF00E5FF);

            btnBg.setText("BG: " + bgLabel);
            applyButtonStyle(btnBg, !"off".equals(currentBg), 0xFF00E5FF);

            btnAec.setText(currentAec ? "AEC: Call" : "Mic: Raw");
            applyButtonStyle(btnAec, currentAec, 0xFF00E5FF);

            btnMic.setText("Mic: " + (currentAudio ? "ON" : "OFF"));
            applyButtonStyle(btnMic, currentAudio, 0xFF34C759);

            btnMode.setText(currentAlwaysOn ? "Always-On" : "On-Demand");
            applyButtonStyle(btnMode, currentAlwaysOn, 0xFF00E5FF);

            for (int i = 0; i < CamConfig.BG_IDS.length; i++) {
                if (bgChips[i] != null) {
                    bgChips[i].setBackground(makeGlassChip(CamConfig.BG_IDS[i].equals(currentBg)));
                }
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        startCameraService();
        attachPreviewIfReady();
    }

    @Override
    protected void onResume() {
        super.onResume();
        startCameraService();
        attachPreviewIfReady();
        polling = true;
        ui.post(statusPoller);
    }

    @Override
    protected void onPause() {
        super.onPause();
        polling = false;
        ui.removeCallbacks(statusPoller);
        detachPreview();
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        previewSurface = new Surface(surface);
        attachPreviewIfReady();
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        Surface s = previewSurface;
        previewSurface = null;
        CameraService svc = CameraService.getInstance();
        if (svc != null) {
            svc.detachPreviewAsync(s, surface);
            return false; // GL thread releases SurfaceTexture after eglDestroySurface
        }
        if (s != null) {
            try { s.release(); } catch (Throwable ignored) {}
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {}

    private void attachPreviewIfReady() {
        if ((previewSurface == null || !previewSurface.isValid())
                && textureView != null && textureView.isAvailable()) {
            SurfaceTexture st = textureView.getSurfaceTexture();
            if (st != null) {
                previewSurface = new Surface(st);
            }
        }
        if (previewSurface == null || !previewSurface.isValid()) return;
        CameraService svc = CameraService.getInstance();
        if (svc != null) {
            svc.setPreviewSurface(previewSurface);
        } else {
            ui.postDelayed(this::attachPreviewIfReady, 250L);
        }
    }

    private void detachPreview() {
        Surface s = previewSurface;
        previewSurface = null;
        CameraService svc = CameraService.getInstance();
        if (svc != null) {
            svc.detachPreviewAsync(s, null);
        } else if (s != null) {
            try { s.release(); } catch (Throwable ignored) {}
        }
    }

    private void startCameraService() {
        Intent i = new Intent(this, CameraService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    private Button makeBtn(String text, boolean active, int accentStrokeColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setShadowLayer(4f, 0f, 1f, 0xCC000000);
        b.setStateListAnimator(null);
        b.setElevation(0f);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setFocusable(true);
        applyButtonStyle(b, active, accentStrokeColor);
        return b;
    }

    private void applyButtonStyle(Button b, boolean active, int accentStrokeColor) {
        b.setTextColor(active ? Color.WHITE : Color.parseColor("#E2E8F0"));
        b.setBackground(makeGlassButton(active, accentStrokeColor));
    }

    /**
     * 3-layer glassmorphism pill:
     *   1) Frosted smoked-glass vertical gradient base
     *   2) Top specular glass reflection highlight
     *   3) Crisp luminous glass rim stroke
     */
    private Drawable makeGlassButton(boolean active, int accentColor) {
        int radius = dp(18);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},
                buildGlassLayer(0x6600B8D4, 0x990A1E2E, 0xFF00E5FF, dp(2), radius));
        states.addState(new int[]{android.R.attr.state_focused},
                buildGlassLayer(0x5200B8D4, 0x880A1E2E, 0xFF00E5FF, dp(2), radius));

        if (active) {
            boolean isGreen = (accentColor == 0xFF34C759);
            int top = isGreen ? 0x991F9D55 : 0x99009EC2;
            int bot = isGreen ? 0xCC0A2416 : 0xCC071826;
            int rim = isGreen ? 0xFF34C759 : 0xFF00E5FF;
            states.addState(new int[]{}, buildGlassLayer(top, bot, rim, dp(1) + 1, radius));
        } else {
            states.addState(new int[]{}, buildGlassLayer(0x88182234, 0xCC090D16, 0x80FFFFFF, dp(1), radius));
        }
        return new RippleDrawable(ColorStateList.valueOf(0x4D00E5FF), states, null);
    }

    private Drawable makeGlassChip(boolean selected) {
        int radius = dp(12);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused},
                buildGlassLayer(0x5200B8D4, 0x990A1E2E, 0xFF00E5FF, dp(2), radius));
        states.addState(new int[]{}, selected
                ? buildGlassLayer(0x7300A8C6, 0xB3081A28, 0xFF00E5FF, dp(2), radius)
                : buildGlassLayer(0x661E2638, 0xBF0A0E17, 0x4DFFFFFF, dp(1), radius));
        return new RippleDrawable(ColorStateList.valueOf(0x4D00E5FF), states, null);
    }

    private LayerDrawable buildGlassLayer(int topBg, int botBg, int rimColor, int rimPx, int radiusPx) {
        GradientDrawable base = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{topBg, botBg});
        base.setCornerRadius(radiusPx);

        GradientDrawable shine = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x52FFFFFF, 0x14FFFFFF, 0x00FFFFFF, 0x00FFFFFF});
        shine.setCornerRadius(radiusPx);

        GradientDrawable rim = new GradientDrawable();
        rim.setColor(Color.TRANSPARENT);
        rim.setStroke(rimPx, rimColor);
        rim.setCornerRadius(radiusPx);

        LayerDrawable ld = new LayerDrawable(new Drawable[]{base, shine, rim});
        int inset = dp(1);
        ld.setLayerInset(1, inset, inset, inset, inset);
        return ld;
    }

    private void addHSpace(LinearLayout parent, int dpVal) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(dpVal), ViewGroup.LayoutParams.MATCH_PARENT));
        parent.addView(v);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static String getIpAddress() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (ni.isLoopback() || !ni.isUp()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr.getAddress().length == 4) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }
}
