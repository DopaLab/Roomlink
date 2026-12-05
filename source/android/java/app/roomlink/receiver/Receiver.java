package app.roomlink.receiver;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;

public final class Receiver extends Activity {
    private static final int BACKGROUND = 0xff201b17;
    private static final int FOREGROUND = 0xfff5efe5;
    private static final int MUTED = 0xffc7b5a8;
    private static final int ACCENT = 0xffe7aa8c;
    private static final int SURFACE = 0xff2c241e;
    private static final int FOCUS = 0xff4a3329;
    private static final int RULE = 0xff59493d;
    private static final String[] QUALITY = { "Auto", "Up to 720p", "Safe mode (540p)" };
    private static final int[] MASK = { 15, 3, 1 };
    private FrameLayout root;
    private SurfaceView pictureView;
    private View videoMenu;
    private PictureGeometry geometry;
    private int pictureFit, pictureZoom;
    private volatile int pcPictureMs, tvPictureMs;
    private boolean playingTvAudio;
    private static final String[] FIT_NAMES = { "Fit · Entire desktop", "Fill · Cover screen", "Stretch · Fill without cropping" };
    private LinearLayout choices;
    private TextView scanState;
    private volatile Connection active;
    private String lastAddress, lastName;
    private int quality, scan;
    private boolean manual, foreground, pcAudio;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        setContentView(root);
        lastAddress = getPreferences(MODE_PRIVATE).getString("address", "");
        lastName = getPreferences(MODE_PRIVATE).getString("name", "");
        quality = Math.max(0, Math.min(QUALITY.length - 1, getPreferences(MODE_PRIVATE).getInt("quality", 0)));
        pcAudio = getPreferences(MODE_PRIVATE).getBoolean("pcAudio", false);
        pictureFit = Math.max(0, Math.min(FIT_NAMES.length - 1, getPreferences(MODE_PRIVATE)
                .getInt("pictureFit", PictureGeometry.FILL)));
        pictureZoom = Math.max(90, Math.min(115, getPreferences(MODE_PRIVATE).getInt("pictureZoom", 100)));
        pcPictureMs = Math.max(0, Math.min(120, getPreferences(MODE_PRIVATE).getInt("pcPictureMs", 0)));
        tvPictureMs = Math.max(-120, Math.min(120, getPreferences(MODE_PRIVATE).getInt("tvPictureMs", 0)));
        root.setClipChildren(true);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) fitPicture();
        });
        home(null);
    }

    @Override protected void onStart() {
        super.onStart();
        foreground = true;
        if (!manual && active == null) search();
    }

    private void home(String detail) {
        leave();
        manual = false;
        LinearLayout panel = page("Roomlink", detail);
        scanState = text("", 14, MUTED);
        choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.VERTICAL);
        add(panel, choices, 6);
        showHosts(new LinkedHashMap<>());
        add(panel, scanState, 8);
        rule(panel, 16);

        Button preset = button("Quality  ·  " + QUALITY[quality], false);
        preset.setOnClickListener(v -> {
            setQuality((quality + 1) % QUALITY.length);
            preset.setText("Quality  ·  " + QUALITY[quality]);
        });
        add(panel, preset, 8);
        Button audio = button(audioLabel(), false);
        audio.setOnClickListener(v -> {
            pcAudio = !pcAudio;
            getPreferences(MODE_PRIVATE).edit().putBoolean("pcAudio", pcAudio).apply();
            audio.setText(audioLabel());
        });
        add(panel, audio, 6);
        if (detail != null && !lastAddress.isEmpty() && quality != 2) {
            Button safe = button("Retry in safe mode", false);
            safe.setOnClickListener(v -> { setQuality(2); begin(lastAddress, lastName); });
            add(panel, safe, 6);
        }
        Button refresh = button("Find PCs again", false);
        refresh.setOnClickListener(v -> search());
        add(panel, refresh, 6);
        Button byAddress = button("Enter PC address", false);
        byAddress.setOnClickListener(v -> enterAddress());
        add(panel, byAddress, 6);
        if (choices.getChildCount() == 0) refresh.requestFocus();
        if (foreground) search();
    }

    private void setQuality(int value) {
        quality = value;
        getPreferences(MODE_PRIVATE).edit().putInt("quality", value).apply();
    }

    private String audioLabel() {
        return pcAudio ? "Sound  ·  Keep on PC" : "Sound  ·  Use PC setting";
    }

    private void showHosts(Map<String, String> found) {
        boolean focus = choices.getChildCount() == 0 || choices.hasFocus();
        choices.removeAllViews();
        if (!lastAddress.isEmpty() && !found.containsKey(lastAddress)) {
            addHost(lastAddress, lastName.isEmpty() ? "Last PC" : lastName, true);
        }
        for (Map.Entry<String, String> pc : found.entrySet())
            addHost(pc.getKey(), pc.getValue(), false);
        if (focus && choices.getChildCount() != 0) choices.getChildAt(0).requestFocus();
    }

    private void addHost(String ip, String name, boolean saved) {
        Button pc = button(name + (saved ? "  ·  Recent" : "  ·  " + ip), choices.getChildCount() == 0);
        pc.setOnClickListener(v -> begin(ip, name));
        add(choices, pc, 6);
    }

    private void search() {
        final int searchId = ++scan;
        scanState.setText("Looking for PCs on your home network…");
        new Thread(() -> {
            try {
                Map<String, String> hosts = Lan.discover();
                runOnUiThread(() -> {
                    if (searchId != scan || manual || active != null || !foreground) return;
                    showHosts(hosts);
                    scanState.setText(hosts.isEmpty()
                            ? "No PCs found. Make your PC available in Roomlink and check the network."
                            : "Select your PC and match the code shown on both screens.");
                });
            } catch (IOException ex) {
                runOnUiThread(() -> {
                    if (searchId == scan && foreground) scanState.setText("Discovery unavailable. Enter the address shown on the PC.");
                });
            }
        }, "Roomlink discovery").start();
    }

    private void enterAddress() {
        manual = true;
        scan++;
        LinearLayout panel = page("Connect by address", "Use the address shown in Roomlink on your PC.");
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setTextColor(FOREGROUND);
        field.setHintTextColor(MUTED);
        field.setHint("192.168.1.20");
        field.setText(lastAddress);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        field.setFilters(new InputFilter[] { new InputFilter.LengthFilter(15) });
        field.setPadding(dp(12), dp(6), dp(12), dp(6));
        field.setBackground(states(SURFACE, FOCUS, ACCENT));
        add(panel, field, 16);
        Button connect = button("Connect", true);
        connect.setOnClickListener(v -> begin(field.getText().toString(), "PC"));
        field.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            connect.performClick();
            return true;
        });
        add(panel, connect, 8);
        Button back = button("Back to PCs", false);
        back.setOnClickListener(v -> home(null));
        add(panel, back, 8);
        field.requestFocus();
    }

    private void begin(String input, String name) {
        try {
            InetAddress ip = Lan.parseAddress(input);
            scan++;
            InputMethodManager keyboard = (InputMethodManager)getSystemService(Context.INPUT_METHOD_SERVICE);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(root.getWindowToken(), 0);

            root.removeAllViews();
            root.setBackgroundColor(0xff000000);
            SurfaceView video = new SurfaceView(this);
            pictureView = video;
            geometry = null;
            FrameLayout.LayoutParams fit = new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER);
            root.addView(video, fit);
            video.setOnClickListener(v -> {
                if (active != null && active.showingVideo) showVideoMenu();
            });
            LinearLayout overlay = new LinearLayout(this);
            overlay.setOrientation(LinearLayout.VERTICAL);
            overlay.setGravity(Gravity.CENTER);
            overlay.setPadding(dp(40), dp(18), dp(40), dp(18));
            overlay.setBackgroundColor(BACKGROUND);
            TextView digits = text("", 48, ACCENT);
            digits.setTypeface(Typeface.MONOSPACE);
            digits.setGravity(Gravity.CENTER);
            digits.setVisibility(View.GONE);
            add(overlay, digits, 0);
            TextView status = text("Connecting to " + name + "…", 21, FOREGROUND);
            status.setGravity(Gravity.CENTER);
            add(overlay, status, 8);
            Button confirm = button("Codes match", true);
            confirm.setGravity(Gravity.CENTER);
            confirm.setVisibility(View.GONE);
            LinearLayout.LayoutParams control = new LinearLayout.LayoutParams(dp(230), -2);
            control.topMargin = dp(22);
            overlay.addView(confirm, control);
            root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

            Connection session = new Connection(ip, name, MASK[quality], pcAudio, overlay, status, digits, confirm);
            active = session;
            confirm.setOnClickListener(v -> session.approve());
            video.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(SurfaceHolder holder) {
                    if (active == session) session.start(holder.getSurface());
                }
                @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
                @Override public void surfaceDestroyed(SurfaceHolder holder) {
                    if (active == session) home("The TV display closed. Select the PC to reconnect.");
                }
            });
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            immersive(true);
        } catch (IOException ex) { home(ex.getMessage()); }
    }

    private LinearLayout page(String title, String detail) {
        root.removeAllViews();
        root.setBackgroundColor(BACKGROUND);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        boolean homePage = "Roomlink".equals(title);
        int available = Math.max(dp(240), getResources().getDisplayMetrics().widthPixels - dp(70));
        boolean wide = homePage && available >= dp(640);
        FrameLayout.LayoutParams fit = new FrameLayout.LayoutParams(
                Math.min(dp(wide ? 895 : 490), available), -1, Gravity.CENTER);
        root.addView(scroll, fit);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setPadding(dp(12), dp(20), dp(12), dp(20));
        LinearLayout masthead = panel;
        if (wide) {
            LinearLayout spread = new LinearLayout(this);
            spread.setGravity(Gravity.CENTER_VERTICAL);
            spread.setPadding(dp(10), 0, dp(10), 0);
            masthead = new LinearLayout(this);
            masthead.setOrientation(LinearLayout.VERTICAL);
            masthead.setPadding(0, dp(18), dp(27), dp(18));
            spread.addView(masthead, new LinearLayout.LayoutParams(0, -2, 1f));
            spread.addView(panel, new LinearLayout.LayoutParams(0, -2, 1.14f));
            scroll.addView(spread, new ScrollView.LayoutParams(-1, -2));
        } else {
            scroll.addView(panel, new ScrollView.LayoutParams(-1, -2));
        }
        TextView headline = text(title, wide ? 54 : 36, FOREGROUND);
        headline.setTypeface(Typeface.create("serif", Typeface.NORMAL));
        add(masthead, headline, 0);
        if (homePage) {
            add(masthead, text("Stream your Windows desktop.", 16, MUTED), 4);
            int art = getResources().getIdentifier("roomlink_masthead", "drawable", getPackageName());
            if (art != 0) {
                ImageView image = new ImageView(this);
                image.setImageResource(art);
                image.setScaleType(wide ? ImageView.ScaleType.FIT_START : ImageView.ScaleType.CENTER_CROP);
                if (wide) {
                    image.setAdjustViewBounds(true);
                    add(masthead, image, 18);
                } else {
                    LinearLayout.LayoutParams imageLayout = new LinearLayout.LayoutParams(-1, dp(80));
                    imageLayout.topMargin = dp(10);
                    masthead.addView(image, imageLayout);
                }
            }
            rule(masthead, 18);
        }
        if (detail != null && !detail.isEmpty()) add(panel, text(detail, 15, ACCENT), 6);
        return panel;
    }

    private Button button(String label, boolean primary) {
        Button view = new Button(this);
        view.setText(label);
        view.setAllCaps(false);
        view.setMinHeight(dp(42));
        view.setTextSize(15);
        view.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        view.setPadding(dp(14), dp(5), dp(14), dp(5));
        view.setStateListAnimator(null);
        view.setTextColor(primary ? BACKGROUND : FOREGROUND);
        view.setBackground(primary ? states(ACCENT, 0xffffd4bd, BACKGROUND)
                : states(SURFACE, FOCUS, ACCENT));
        return view;
    }

    private void leave() {
        Connection old = active;
        active = null;
        if (old != null) old.close();
        closeVideoMenu();
        pictureView = null;
        geometry = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        immersive(false);
    }

    @Override public void onBackPressed() {
        if (videoMenu != null) closeVideoMenu();
        else if (active != null || manual) home(null);
        else super.onBackPressed();
    }

    @Override protected void onStop() {
        foreground = false;
        scan++;
        if (active != null) home(null);
        super.onStop();
    }

    private void immersive(boolean playing) {
        getWindow().getDecorView().setSystemUiVisibility(playing ? View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION : 0);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (active != null && active.showingVideo && videoMenu == null &&
                (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_MENU)) {
            if (event.getAction() == KeyEvent.ACTION_UP) showVideoMenu();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void fitPicture() {
        if (pictureView == null || geometry == null || root.getWidth() <= 0 || root.getHeight() <= 0) return;
        int[] size = geometry.layout(root.getWidth(), root.getHeight(), pictureFit, pictureZoom);
        FrameLayout.LayoutParams current = (FrameLayout.LayoutParams) pictureView.getLayoutParams();
        if (current.width == size[0] && current.height == size[1] &&
                current.leftMargin == size[2] && current.topMargin == size[3]) return;
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(size[0], size[1], Gravity.TOP | Gravity.LEFT);
        params.leftMargin = size[2];
        params.topMargin = size[3];
        pictureView.setLayoutParams(params);
    }

    private void savePicture() {
        getPreferences(MODE_PRIVATE).edit().putInt("pictureFit", pictureFit).putInt("pictureZoom", pictureZoom)
                .putInt("pcPictureMs", pcPictureMs).putInt("tvPictureMs", tvPictureMs).apply();
    }

    private void showVideoMenu() {
        if (videoMenu != null || pictureView == null) return;
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setBackground(fill(0xf2201b17, RULE));
        controls.setPadding(dp(18), dp(13), dp(18), dp(13));
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(dp(320), -2, Gravity.CENTER_VERTICAL | Gravity.END);
        at.setMarginEnd(dp(24));
        root.addView(controls, at);
        videoMenu = controls;
        add(controls, text("Picture and sound", 21, FOREGROUND), 0);
        Button fit = button(FIT_NAMES[pictureFit], true);
        add(controls, fit, 8);
        fit.setOnClickListener(v -> {
            pictureFit = (pictureFit + 1) % FIT_NAMES.length;
            fit.setText(FIT_NAMES[pictureFit]);
            fitPicture();
            savePicture();
        });

        TextView zoom = adjustable(controls, "Zoom  " + pictureZoom + "%", step -> {
            pictureZoom = Math.max(90, Math.min(115, pictureZoom + step));
            fitPicture();
            savePicture();
            return "Zoom  " + pictureZoom + "%";
        });
        TextView timing = adjustable(controls, timingText(), step -> {
            if (playingTvAudio) tvPictureMs = Math.max(-120, Math.min(120, tvPictureMs + step * 10));
            else pcPictureMs = Math.max(0, Math.min(120, pcPictureMs + step * 10));
            savePicture();
            return timingText();
        });
        Button reset = button("Reset picture and timing", false);
        reset.setOnClickListener(v -> {
            pictureFit = PictureGeometry.FILL;
            pictureZoom = 100;
            if (playingTvAudio) tvPictureMs = 0;
            else pcPictureMs = 0;
            fit.setText(FIT_NAMES[pictureFit]);
            zoom.setText("Zoom  100%");
            timing.setText(timingText());
            fitPicture();
            savePicture();
        });
        add(controls, reset, 8);
        Button done = button("Done", false);
        done.setOnClickListener(v -> closeVideoMenu());
        add(controls, done, 6);
        fit.requestFocus();
    }

    private interface Adjust { String step(int amount); }

    private TextView adjustable(LinearLayout panel, String current, Adjust change) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView value = text(current, 14, FOREGROUND);
        Button minus = button("−", false);
        Button plus = button("+", false);
        minus.setGravity(Gravity.CENTER);
        plus.setGravity(Gravity.CENTER);
        minus.setContentDescription("Decrease " + current.split("  ")[0]);
        plus.setContentDescription("Increase " + current.split("  ")[0]);
        row.addView(minus, new LinearLayout.LayoutParams(dp(50), -2));
        value.setGravity(Gravity.CENTER);
        row.addView(value, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(plus, new LinearLayout.LayoutParams(dp(50), -2));
        minus.setOnClickListener(v -> value.setText(change.step(-1)));
        plus.setOnClickListener(v -> value.setText(change.step(1)));
        add(panel, row, 6);
        return value;
    }

    private String timingText() {
        int value = playingTvAudio ? tvPictureMs : pcPictureMs;
        return "Picture timing  " + (value == 0 ? (playingTvAudio ? "Auto" : "0 ms")
                : (value > 0 ? "+" : "−") + Math.abs(value) + " ms");
    }

    private void closeVideoMenu() {
        if (videoMenu == null) return;
        root.removeView(videoMenu);
        videoMenu = null;
    }

    private TextView text(String copy, int size, int color) {
        TextView view = new TextView(this);
        view.setText(copy);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private void add(LinearLayout parent, View view, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(view, params);
    }

    private void rule(LinearLayout parent, int margin) {
        View line = new View(this);
        line.setBackgroundColor(RULE);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1));
        params.topMargin = dp(margin);
        parent.addView(line, params);
    }

    private GradientDrawable fill(int color, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(3));
        if (stroke != 0) shape.setStroke(dp(2), stroke);
        return shape;
    }

    private StateListDrawable states(int normal, int selected, int stroke) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] { android.R.attr.state_focused }, fill(selected, stroke));
        states.addState(new int[] {}, fill(normal, 0));
        return states;
    }

    private int dp(float count) {
        return Math.round(count * getResources().getDisplayMetrics().density);
    }

    private final class Connection {
        private final InetAddress ip;
        private final String name;
        private final int qualityMask;
        private final boolean pcOnly;
        private final View overlay;
        private final TextView status, digits;
        private final Button confirm;
        private final Socket wire = new Socket();
        private final CountDownLatch accepted = new CountDownLatch(1);
        private volatile boolean closed;
        private volatile boolean showingVideo;
        private boolean started;

        Connection(InetAddress ip, String name, int qualityMask, boolean pcOnly, View overlay, TextView status,
                   TextView digits, Button confirm) {
            this.ip = ip;
            this.name = name;
            this.qualityMask = qualityMask;
            this.pcOnly = pcOnly;
            this.overlay = overlay;
            this.status = status;
            this.digits = digits;
            this.confirm = confirm;
        }

        void start(Surface surface) {
            if (started) return;
            started = true;
            new Thread(() -> receive(surface), "Roomlink receiver").start();
        }

        void approve() {
            confirm.setVisibility(View.GONE);
            digits.setVisibility(View.GONE);
            status.setText("Waiting for approval on your PC…");
            accepted.countDown();
        }

        private void receive(Surface surface) {
            try {
                int mask = Playback.supportedModes() & qualityMask;
                if (mask == 0) throw new IOException("The selected quality is incompatible with this TV. Choose Auto.");
                wire.setTcpNoDelay(true);
                wire.setReceiveBufferSize(128 * 1024);
                wire.connect(new InetSocketAddress(ip, Lan.STREAM_PORT), 6500);
                wire.setSoTimeout(15000);
                try (SSLSocket link = Lan.encrypted(wire, ip)) {
                    link.startHandshake();
                    DataInputStream in = new DataInputStream(new BufferedInputStream(link.getInputStream(), 16384));
                    DataOutputStream out = new DataOutputStream(link.getOutputStream());
                    String code = Lan.confirm(link, in, out, mask | 0x20 | 0x40 | (pcOnly ? 0x80 : 0));
                    runOnUiThread(() -> {
                        if (active != this) return;
                        digits.setText(code.substring(0, 3) + " " + code.substring(3));
                        digits.setVisibility(View.VISIBLE);
                        status.setText("Match this code on both screens, then approve.");
                        confirm.setVisibility(View.VISIBLE);
                        confirm.requestFocus();
                    });
                    if (!accepted.await(65, TimeUnit.SECONDS)) throw new IOException("Pairing expired. Select the PC again.");
                    if (closed) return;
                    link.setSoTimeout(70000);
                    int reply = in.readUnsignedByte();
                    if (reply == 1) throw new IOException("Pairing was declined on the PC.");
                    if (reply == 2) throw new IOException("The PC and TV could not agree on a quality preset.");
                    if (reply != 4) throw new IOException("Update Roomlink on both the PC and the TV.");
                    out.writeByte('O');
                    out.flush();
                    rememberPc();
                    post("Approved. Windows is starting screen capture…");
                    link.setSoTimeout(90000);
                    reply = in.readUnsignedByte();
                    if (reply == 6) {
                        Lan.acknowledgeLinkCheck(in, out);
                        reply = in.readUnsignedByte();
                    }
                    if (reply == 3) throw new IOException(Lan.readFailure(in));
                    if (reply != 0 && reply != 5) throw new IOException("Unexpected video setup message from Windows.");
                    int mode = in.readUnsignedByte();
                    int audio = in.readUnsignedByte();
                    if (mode >= Playback.MODES.length || (mask & (1 << mode)) == 0 || audio > 1)
                        throw new IOException("The PC selected an unsupported video profile.");
                    PictureGeometry picture = PictureGeometry.read(in, Playback.MODES[mode], reply == 5);
                    runOnUiThread(() -> {
                        if (active != this) return;
                        geometry = picture;
                        playingTvAudio = audio == 1;
                        fitPicture();
                    });
                    link.setSoTimeout(18000);
                    post("Waiting for the first video frame…");
                    try (Playback playback = new Playback(surface, mode, audio == 1, () -> {
                        if (showingVideo) return;
                        showingVideo = true;
                        runOnUiThread(() -> {
                            if (active == this) overlay.setVisibility(View.GONE);
                        });
                    }, () -> audio == 1 ? tvPictureMs : pcPictureMs)) {
                        playback.play(in);
                    } catch (Exception ex) {
                        if (!closed) try { Lan.report(out, explain(ex)); } catch (IOException ignored) { }
                        throw ex;
                    }
                }
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    if (active == this) home(explain(ex));
                });
            } finally {
                close();
            }
        }

        private String explain(Exception ex) {
            if (ex instanceof SSLHandshakeException) return "Secure pairing failed. Update both Roomlink apps and retry.";
            if (ex instanceof SocketTimeoutException) return showingVideo
                    ? "The stream stalled. Reconnect or use a lower quality."
                    : "Windows stopped responding before video arrived. Check the last result in Roomlink on your PC.";
            if (ex instanceof EOFException) return showingVideo
                    ? "The PC ended the stream."
                    : "The PC disconnected before video arrived. Check the last result on the PC.";
            return ex.getMessage() == null ? "Unable to play this stream." : ex.getMessage();
        }

        private void rememberPc() {
            runOnUiThread(() -> {
                if (active != this) return;
                lastAddress = ip.getHostAddress();
                lastName = name;
                getPreferences(MODE_PRIVATE).edit().putString("address", lastAddress).putString("name", name).apply();
            });
        }

        private void post(String detail) {
            runOnUiThread(() -> { if (active == this) status.setText(detail); });
        }

        void close() {
            closed = true;
            accepted.countDown();
            try { wire.close(); } catch (IOException ignored) { }
        }
    }
}
