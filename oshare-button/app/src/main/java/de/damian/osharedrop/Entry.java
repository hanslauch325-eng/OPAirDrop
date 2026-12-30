package de.damian.osharedrop;

import android.app.Activity;
import android.app.BroadcastOptions;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/** Shows nearby AirDrop devices inside OnePlus/OPPO Share and hands the files to OPAirDrop. */
public final class Entry extends XposedModule {
    private static final String TAG = "OShareDrop";
    // OnePlus devices and OPPO devices ship the same app under different package names.
    private static final String ONEPLUS = "com.oneplus.oshare";
    private static final String OPPO = "com.coloros.oshare";
    private static final String TARGET = "com.oshare.airdrop";
    private static final String PANEL_TAG = "de.damian.osharedrop.panel";

    private boolean installed;

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String packageName = param.getPackageName();
        if (installed || !(ONEPLUS.equals(packageName) || OPPO.equals(packageName))) return;
        try {
            hook(Dialog.class.getDeclaredMethod("show")).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    decorate((Dialog) chain.getThisObject());
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "panel not added", t);
                }
                return result;
            });
            installed = true;
            log(Log.INFO, TAG, "hook installed");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook failed", t);
        }
    }

    private void decorate(Dialog dialog) {
        Activity activity = activityOf(dialog.getContext());
        if (activity == null) activity = dialog.getOwnerActivity();
        if (activity == null) return;
        String name = activity.getClass().getName();
        if (!name.equals("com.oplus.oshare.ui.ShareActivity")
                && !name.equals("com.oplus.oshare.ui.IOSShareActivity")) return;
        Window window = dialog.getWindow();
        if (window == null || window.getDecorView().findViewWithTag(PANEL_TAG) != null) return;

        DevicePanel panel = new DevicePanel(activity);
        panel.setTag(PANEL_TAG);
        float dp = activity.getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        layout.topMargin = (int) (48 * dp);
        layout.setMarginStart((int) (16 * dp));
        layout.setMarginEnd((int) (16 * dp));
        dialog.addContentView(panel, layout);
        log(Log.INFO, TAG, "device panel added to " + name);
    }

    /** The "AirDrop" card: asks OPAirDrop for nearby devices while it is on screen. */
    private final class DevicePanel extends LinearLayout {
        private final Activity host;
        private final float dp;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final TextView status;
        private final LinearLayout row;
        private String shown = "";

        private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            show(message.getData());
            return true;
        }));

        private final Runnable heartbeat = new Runnable() {
            @Override
            public void run() {
                if (!host.isFinishing() && getWindowVisibility() == View.VISIBLE) ping();
                main.postDelayed(this, 4000);
            }
        };

        DevicePanel(Activity host) {
            super(host);
            this.host = host;
            dp = host.getResources().getDisplayMetrics().density;
            setOrientation(VERTICAL);
            setPadding(px(16), px(12), px(16), px(12));
            GradientDrawable card = new GradientDrawable();
            card.setColor(Color.argb(235, 28, 28, 30));
            card.setCornerRadius(24 * dp);
            setBackground(card);
            setElevation(12 * dp);
            setClickable(true);

            TextView title = text("AirDrop", 18, Color.WHITE);
            addView(title);
            status = text("Suche iPhones…", 13, Color.LTGRAY);
            addView(status);
            HorizontalScrollView scroll = new HorizontalScrollView(host);
            row = new LinearLayout(host);
            scroll.addView(row);
            addView(scroll);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            main.post(heartbeat);
        }

        @Override
        protected void onDetachedFromWindow() {
            main.removeCallbacks(heartbeat);
            command(host, "stop", null);
            super.onDetachedFromWindow();
        }

        private void ping() {
            command(host, "ping", inbox);
        }

        private void show(Bundle data) {
            ArrayList<String> keys = data.getStringArrayList("keys");
            ArrayList<String> labels = data.getStringArrayList("labels");
            ArrayList<String> kinds = data.getStringArrayList("kinds");
            if (keys == null || labels == null || kinds == null) return;
            String problem = data.getString("status");
            status.setText(!keys.isEmpty() ? "Antippen zum Senden"
                    : problem != null ? problem : "Suche iPhones…");
            String now = keys.toString() + labels;
            if (now.equals(shown)) return;
            shown = now;
            row.removeAllViews();
            for (int i = 0; i < keys.size(); i++) row.addView(device(keys.get(i), labels.get(i), kinds.get(i)));
        }

        private View device(String key, String label, String kind) {
            LinearLayout cell = new LinearLayout(host);
            cell.setOrientation(VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(px(6), px(8), px(6), px(2));
            TextView icon = text(kind.startsWith("Mac") ? "Mac" : kind.startsWith("iPad") ? "iPad" : "\uD83D\uDCF1",
                    kind.startsWith("Mac") || kind.startsWith("iPad") ? 14 : 24, Color.WHITE);
            icon.setGravity(Gravity.CENTER);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(Color.rgb(10, 132, 255));
            icon.setBackground(circle);
            cell.addView(icon, new LayoutParams(px(52), px(52)));
            TextView name = text(label, 12, Color.WHITE);
            name.setGravity(Gravity.CENTER);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            cell.addView(name, new LayoutParams(px(76), ViewGroup.LayoutParams.WRAP_CONTENT));
            cell.setOnClickListener(v -> {
                main.removeCallbacks(heartbeat);
                command(host, "stop", null);
                forward(host, key, label);
            });
            return cell;
        }

        private TextView text(String value, int sp, int color) {
            TextView view = new TextView(host);
            view.setText(value);
            view.setTextSize(sp);
            view.setTextColor(color);
            return view;
        }

        private int px(int value) {
            return (int) (value * dp);
        }
    }

    private void command(Context context, String command, Messenger inbox) {
        try {
            Intent intent = new Intent();
            intent.setClassName(TARGET, TARGET + ".ShareBridgeReceiver");
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            intent.putExtra("cmd", command);
            if (inbox != null) {
                Bundle extras = new Bundle();
                extras.putBinder("client", inbox.getBinder());
                intent.putExtras(extras);
            }
            context.sendBroadcast(intent, null,
                    BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "bridge command failed", t);
        }
    }

    private void forward(Activity activity, String targetKey, String targetLabel) {
        try {
            Intent source = activity.getIntent();
            ArrayList<Uri> uris = collect(source);
            CharSequence text = source.getCharSequenceExtra(Intent.EXTRA_TEXT);
            Bundle extras = source.getExtras();
            log(Log.INFO, TAG, "action=" + source.getAction() + " files=" + uris.size()
                    + " extras=" + (extras == null ? "none" : extras.keySet()));
            if (uris.isEmpty() && text == null) {
                Toast.makeText(activity, "AirDrop: keine Dateien gefunden", Toast.LENGTH_LONG).show();
                return;
            }
            Intent send = new Intent(uris.size() > 1 ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
            send.setClassName(TARGET, TARGET + ".SendActivity");
            send.putExtra("oshare.target.key", targetKey);
            send.putExtra("oshare.target.label", targetLabel);
            send.setType(source.getType() != null ? source.getType() : uris.isEmpty() ? "text/plain" : "*/*");
            if (text != null) send.putExtra(Intent.EXTRA_TEXT, text);
            if (!uris.isEmpty()) {
                if (uris.size() == 1) send.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                ClipData clip = ClipData.newRawUri("files", uris.get(0));
                for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
                send.setClipData(clip);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            send.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(send);
            activity.finish();
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "handover failed", t);
            Toast.makeText(activity, "AirDrop: " + t.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
        }
    }

    /** OnePlus Share is opened in several ways, so look at every place a file can be. */
    private static ArrayList<Uri> collect(Intent intent) {
        LinkedHashSet<Uri> found = new LinkedHashSet<>();
        Bundle extras = intent.getExtras();
        if (extras != null) {
            for (String key : extras.keySet()) add(found, extras.get(key));
        }
        ClipData clip = intent.getClipData();
        if (found.isEmpty() && clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) add(found, clip.getItemAt(i).getUri());
        }
        return new ArrayList<>(found);
    }

    private static void add(LinkedHashSet<Uri> found, Object value) {
        if (value instanceof Uri) found.add((Uri) value);
        else if (value instanceof List) for (Object item : (List<?>) value) add(found, item);
        else if (value instanceof Object[]) for (Object item : (Object[]) value) add(found, item);
    }

    private static Activity activityOf(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) return (Activity) context;
            context = ((ContextWrapper) context).getBaseContext();
        }
        return null;
    }
}
