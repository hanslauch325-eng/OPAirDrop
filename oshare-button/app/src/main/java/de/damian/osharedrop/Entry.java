package de.damian.osharedrop;

import android.app.Activity;
import android.app.Application;
import android.app.BroadcastOptions;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Messenger;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * Puts nearby AirDrop devices into the device list of OnePlus/OPPO Share, sends to them from there
 * and lets the Share visibility switch turn AirDrop receiving on and off.
 */
public final class Entry extends XposedModule {
    private static final String TAG = "OShareDrop";
    // OnePlus devices and OPPO devices ship the same app under different package names.
    private static final String ONEPLUS = "com.oneplus.oshare";
    private static final String OPPO = "com.coloros.oshare";
    private static final String TARGET = "com.oshare.airdrop";
    private static final String ADAPTER = "com.oplus.oshare.ui.DeviceAdapter";
    private static final String SWITCH = "oshare_state";
    private static final int EVERYONE = 1;
    private static final int RUNNING = 1;
    private static final int SENT = 2;
    private static final int FAILED = 3;

    private boolean installed;
    /** Share's own live alert for sending, if this Share version is known. */
    private LiveAlert alert;
    private Session session;

    // Parts of Share's device list, found by signature because the names are obfuscated.
    private Method setItems;
    private Field itemsField;
    private Class<?> itemClass;
    /** Our list entries, mapped to the AirDrop key each one stands for. */
    private final Map<Object, String> ours = new IdentityHashMap<>();
    /** What Share itself last put into each adapter. */
    private final Map<Object, ArrayList<Object>> originals = new WeakHashMap<>();
    /** Row views currently showing one of our entries. */
    private final Map<Object, String> bound = new WeakHashMap<>();

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String packageName = param.getPackageName();
        if (installed || !(ONEPLUS.equals(packageName) || OPPO.equals(packageName))) return;
        installed = true;
        try {
            hook(Instrumentation.class.getDeclaredMethod("callApplicationOnCreate", Application.class))
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            watchSwitch((Application) chain.getArg(0));
                        } catch (Throwable t) {
                            log(Log.ERROR, TAG, "switch not watched", t);
                        }
                        return result;
                    });
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "switch hook failed", t);
        }
        try {
            alert = new LiveAlert(param.getClassLoader(), OPPO.equals(packageName));
            hook(alert.cancelFromCard).intercept(chain -> {
                String id = (String) chain.getArg(0);
                if (id == null || !id.startsWith(LiveAlert.PREFIX)) return chain.proceed();
                alert.cancel();
                return null;
            });
        } catch (Throwable t) {
            alert = null;
            log(Log.ERROR, TAG, "no live alert for this Share version", t);
        }
        try {
            hookList(param.getClassLoader());
            hook(Dialog.class.getDeclaredMethod("show")).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    attach((Dialog) chain.getThisObject());
                } catch (Throwable t) {
                    log(Log.ERROR, TAG, "session not started", t);
                }
                return result;
            });
            log(Log.INFO, TAG, "hooks installed");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "list hook failed", t);
        }
    }

    // ---------------------------------------------------------------- visibility switch

    private void watchSwitch(Application app) {
        ContentResolver resolver = app.getContentResolver();
        ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            private int last = -1;

            @Override
            public void onChange(boolean selfChange) {
                int value = Settings.System.getInt(resolver, SWITCH, 0);
                if (value == last) return;
                last = value;
                Intent intent = bridge("receive");
                intent.putExtra("on", value == EVERYONE);
                send(app, intent);
                log(Log.INFO, TAG, "share visibility " + value);
            }
        };
        resolver.registerContentObserver(Settings.System.getUriFor(SWITCH), false, observer);
        observer.onChange(false);
    }

    // ---------------------------------------------------------------- device list

    private void hookList(ClassLoader loader) throws Exception {
        Class<?> adapter = Class.forName(ADAPTER, false, loader);
        Class<?> holder = Class.forName(ADAPTER + "$b", false, loader);
        Method bind = null;
        for (Method method : adapter.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (method.getReturnType() != void.class || Modifier.isStatic(method.getModifiers())) continue;
            if (types.length == 1 && types[0] == ArrayList.class) setItems = method;
            if (types.length == 2 && types[0] == holder && types[1] == int.class) bind = method;
            if (types.length == 3 && types[1] == holder && types[2] == int.class) itemClass = types[0];
        }
        for (Field field : adapter.getDeclaredFields()) {
            if (field.getType() == ArrayList.class) itemsField = field;
        }
        if (setItems == null || bind == null || itemClass == null || itemsField == null) {
            throw new IllegalStateException("unknown Share version: list not recognised");
        }
        setItems.setAccessible(true);
        itemsField.setAccessible(true);

        hook(setItems).intercept(chain -> {
            Object target = chain.getThisObject();
            ArrayList<Object> list = new ArrayList<>((ArrayList<?>) chain.getArg(0));
            list.removeIf(ours::containsKey);
            originals.put(target, list);
            Session now = session;
            if (now != null && now.target == target && !now.entries.isEmpty()) {
                list = new ArrayList<>(list);
                list.addAll(now.entries.values());
            }
            return chain.proceed(new Object[] {list});
        });
        hook(bind).intercept(chain -> {
            Object row = chain.getArg(0);
            int position = (Integer) chain.getArg(1);
            List<?> list = (List<?>) itemsField.get(chain.getThisObject());
            String key = position >= 0 && position < list.size() ? ours.get(list.get(position)) : null;
            Session now = session;
            if (key == null || now == null) {
                bound.remove(row);
                return chain.proceed();
            }
            bound.put(row, key);
            try {
                now.render(row, key);
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "row not drawn", t);
            }
            return null;
        });
    }

    private Object newEntry(String key, String label) throws Exception {
        Object item = itemClass.getConstructor().newInstance();
        itemClass.getMethod("w", String.class).invoke(item, "airdrop:" + key);
        itemClass.getMethod("F", String.class).invoke(item, label);
        Method setState = itemClass.getMethod("I", Object.class);
        ClassLoader loader = itemClass.getClassLoader();
        try {
            setState.invoke(item, idle(loader, "com.oplus.oshare.OplusOshareState"));
        } catch (java.lang.reflect.InvocationTargetException otherFlavour) {
            setState.invoke(item, idle(loader, "com.color.oshare.ColorOshareState"));
        }
        return item;
    }

    private static Object idle(ClassLoader loader, String name) throws Exception {
        return Class.forName(name, false, loader).getField("IDLE").get(null);
    }

    private void attach(Dialog dialog) {
        Activity activity = activityOf(dialog.getContext());
        if (activity == null) activity = dialog.getOwnerActivity();
        if (activity == null) return;
        String name = activity.getClass().getName();
        if (!name.equals("com.oplus.oshare.ui.ShareActivity")
                && !name.equals("com.oplus.oshare.ui.IOSShareActivity")) return;
        Window window = dialog.getWindow();
        if (window == null || window.getDecorView().findViewWithTag(TAG) != null) return;

        Session next = new Session(activity, window.getDecorView());
        next.setTag(TAG);
        session = next;
        dialog.addContentView(next, new ViewGroup.LayoutParams(1, 1));
        log(Log.INFO, TAG, "session started in " + name);
    }

    /** Lives invisibly in Share's dialog: asks OPAirDrop for devices and keeps the list current. */
    private final class Session extends View {
        private final Activity host;
        private final View root;
        private final Handler main = new Handler(Looper.getMainLooper());
        final LinkedHashMap<String, Object> entries = new LinkedHashMap<>();
        private final Map<String, String> labels = new LinkedHashMap<>();
        private final Map<String, String> kinds = new LinkedHashMap<>();
        Object target;
        private String txKey;
        private String txLine;
        private int txPermille;
        private int txState;
        private long txStarted;

        private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            try {
                update(message.getData());
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "update failed", t);
            }
            return true;
        }));

        private final Runnable heartbeat = new Runnable() {
            @Override
            public void run() {
                if (!host.isFinishing() && getWindowVisibility() == View.VISIBLE) {
                    command("ping");
                    try {
                        place();
                    } catch (Throwable t) {
                        log(Log.ERROR, TAG, "list not updated", t);
                    }
                }
                main.postDelayed(this, txState == RUNNING ? 700 : 2500);
            }
        };

        Session(Activity host, View root) {
            super(host);
            this.host = host;
            this.root = root;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            main.post(heartbeat);
        }

        @Override
        protected void onDetachedFromWindow() {
            main.removeCallbacks(heartbeat);
            command("stop");
            if (session == this) {
                session = null;
                bound.clear();
                ours.clear();
            }
            super.onDetachedFromWindow();
        }

        private void command(String command) {
            Intent intent = bridge(command);
            if (command.equals("ping")) {
                Bundle extras = new Bundle();
                extras.putBinder("client", inbox.getBinder());
                intent.putExtras(extras);
            }
            Entry.this.send(host, intent);
        }

        private void update(Bundle data) throws Exception {
            ArrayList<String> keys = data.getStringArrayList("keys");
            ArrayList<String> names = data.getStringArrayList("labels");
            ArrayList<String> types = data.getStringArrayList("kinds");
            if (keys != null && names != null && types != null) {
                LinkedHashMap<String, Object> next = new LinkedHashMap<>();
                for (int i = 0; i < keys.size(); i++) {
                    String key = keys.get(i);
                    Object item = entries.get(key);
                    if (item == null || !names.get(i).equals(labels.get(key))) {
                        item = newEntry(key, names.get(i));
                        ours.put(item, key);
                    }
                    labels.put(key, names.get(i));
                    kinds.put(key, types.get(i));
                    next.put(key, item);
                }
                // The device being sent to stays listed while the transfer runs.
                if (txState != 0 && txKey != null && !next.containsKey(txKey) && entries.containsKey(txKey)) {
                    next.put(txKey, entries.get(txKey));
                }
                boolean changed = !new ArrayList<>(next.values()).equals(new ArrayList<>(entries.values()));
                entries.clear();
                entries.putAll(next);
                if (changed && target != null) apply(target);
            }
            int state = data.getInt("txState", 0);
            if (state != 0) {
                txState = state;
                txKey = data.getString("txKey");
                txLine = data.getString("txLine");
                txPermille = data.getInt("txPermille", -1);
            } else if (txState != 0 && SystemClock.elapsedRealtime() - txStarted > 10_000L) {
                txState = 0;
                txKey = null;
            }
            place();
            for (Map.Entry<Object, String> row : new ArrayList<>(bound.entrySet())) {
                render(row.getKey(), row.getValue());
            }
        }

        /** Hands Share's own list back to the adapter; the hook appends our entries. */
        private void apply(Object adapter) throws Exception {
            ArrayList<Object> list = originals.get(adapter);
            if (list == null) {
                list = new ArrayList<>((List<?>) itemsField.get(adapter));
                list.removeIf(ours::containsKey);
            }
            setItems.invoke(adapter, new ArrayList<>(list));
        }

        /** Picks the device row on screen (the last one, or any if none is shown) and fills it. */
        private void place() throws Exception {
            List<View> views = new ArrayList<>();
            List<Object> adapters = new ArrayList<>();
            find(root, views, adapters);
            if (adapters.isEmpty()) return;
            int chosen = -1;
            int current = adapters.indexOf(target);
            if (current >= 0 && views.get(current).isShown()) chosen = current;
            for (int i = adapters.size() - 1; chosen < 0 && i >= 0; i--) {
                if (views.get(i).isShown()) chosen = i;
            }
            if (chosen < 0) chosen = current >= 0 ? current : adapters.size() - 1;
            Object next = adapters.get(chosen);
            Object previous = target;
            target = next;
            if (previous != null && previous != next) apply(previous);
            if (entries.isEmpty()) return;
            List<?> shown = (List<?>) itemsField.get(next);
            if (!shown.containsAll(entries.values())) apply(next);
            View view = views.get(chosen);
            while (view != null && view != root) {
                if (view.getVisibility() != View.VISIBLE) view.setVisibility(View.VISIBLE);
                view = view.getParent() instanceof View ? (View) view.getParent() : null;
            }
        }

        private void find(View view, List<View> views, List<Object> adapters) throws Exception {
            Object adapter = adapterOf(view);
            if (adapter != null) {
                views.add(view);
                adapters.add(adapter);
                return;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) find(group.getChildAt(i), views, adapters);
            }
        }

        private Object adapterOf(View view) throws Exception {
            if (!(view instanceof ViewGroup)) return null;
            for (Class<?> type = view.getClass(); type != null && type != ViewGroup.class; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    if (field.getType().isPrimitive() || !field.getType().isAssignableFrom(setItems.getDeclaringClass())
                            || field.getType() == Object.class) continue;
                    field.setAccessible(true);
                    Object value = field.get(view);
                    if (value != null && value.getClass() == setItems.getDeclaringClass()) return value;
                }
            }
            return null;
        }

        /** Draws one of our entries with the views of a Share row. */
        void render(Object row, String key) throws Exception {
            String label = labels.get(key);
            String kind = kinds.get(key);
            boolean mine = txState != 0 && key.equals(txKey);
            TextView name = part(row, "f", TextView.class);
            if (name != null) {
                name.setText(label);
                name.setVisibility(View.VISIBLE);
            }
            TextView status = part(row, "j", TextView.class);
            if (status != null) {
                String line = !mine ? "AirDrop"
                        : txState == SENT ? "Gesendet"
                        : txLine != null ? txLine
                        : "Verbinde\u2026";
                status.setText(line);
                status.setTextColor(mine && txState == FAILED ? Color.rgb(255, 69, 58) : Color.rgb(142, 142, 147));
                status.setVisibility(View.VISIBLE);
            }
            View badge = part(row, "e", View.class);
            if (badge != null) badge.setVisibility(View.INVISIBLE);
            View animation = part(row, "b", View.class);
            if (animation != null) animation.setVisibility(View.INVISIBLE);
            View progress = part(row, "d", View.class);
            if (progress != null) {
                boolean running = mine && txState == RUNNING;
                progress.setVisibility(running ? View.VISIBLE : View.GONE);
                if (running) {
                    progress.getClass().getMethod("setProgress", int.class)
                            .invoke(progress, Math.max(0, txPermille) / 10);
                }
            }
            ImageView background = part(row, "h", ImageView.class);
            if (background != null) {
                background.setImageDrawable(new Avatar(kind == null ? "iPhone" : kind));
                background.setVisibility(View.VISIBLE);
            }
            ImageView icon = part(row, "i", ImageView.class);
            if (icon != null) icon.setImageDrawable(null);
            View click = part(row, "g", View.class);
            if (click != null) click.setOnClickListener(v -> tap(key));
        }

        private <T> T part(Object row, String getter, Class<T> type) {
            try {
                Object value = row.getClass().getMethod(getter).invoke(row);
                return type.isInstance(value) ? type.cast(value) : null;
            } catch (Exception missing) {
                return null;
            }
        }

        private void tap(String key) {
            if (txState == RUNNING) {
                if (key.equals(txKey)) {
                    if (alert != null) alert.cancel();
                    else command("cancel");
                }
                else Toast.makeText(host, "AirDrop sendet noch", Toast.LENGTH_SHORT).show();
                return;
            }
            if (!forward(host, key, labels.get(key), alert != null)) return;
            if (alert != null) {
                alert.begin(host.getApplicationContext(), entries.get(key), labels.get(key), count(host.getIntent()));
            }
            txKey = key;
            txLine = null;
            txPermille = 0;
            txState = RUNNING;
            txStarted = SystemClock.elapsedRealtime();
            main.removeCallbacks(heartbeat);
            main.postDelayed(heartbeat, 700);
            try {
                for (Map.Entry<Object, String> row : new ArrayList<>(bound.entrySet())) {
                    render(row.getKey(), row.getValue());
                }
            } catch (Exception t) {
                log(Log.ERROR, TAG, "row not drawn", t);
            }
        }
    }

    private static int count(Intent source) {
        return Math.max(1, collect(source).size());
    }

    /**
     * Drives the live alert Share uses for its own transfers. It outlives the share sheet,
     * so it asks OPAirDrop for the state itself.
     */
    private final class LiveAlert {
        static final String PREFIX = "airdrop-";
        final Method cancelFromCard;
        private final Method instance;
        private final Method register;
        private final Method start;
        private final Method percent;
        private final Method complete;
        private final Method fail;
        private final Method canceled;
        private final Constructor<?> data;
        private final Handler main = new Handler(Looper.getMainLooper());
        private Context app;
        private String id;
        private int shown;
        private long heard;
        private boolean cancelled;

        private final Messenger inbox = new Messenger(new Handler(Looper.getMainLooper(), message -> {
            try {
                update(message.getData());
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "live alert not updated", t);
            }
            return true;
        }));

        private final Runnable poll = new Runnable() {
            @Override
            public void run() {
                if (id == null) return;
                if (SystemClock.elapsedRealtime() - heard > 30_000L) {
                    finish(fail);
                    return;
                }
                Intent intent = bridge("status");
                Bundle extras = new Bundle();
                extras.putBinder("client", inbox.getBinder());
                intent.putExtras(extras);
                send(app, intent);
                main.postDelayed(this, 800);
            }
        };

        LiveAlert(ClassLoader loader, boolean oppo) throws Exception {
            String name = "com.oplus.oshare.seeding.SendingSeedlingCard";
            Class<?> card = Class.forName(name, false, loader);
            Class<?> info = Class.forName(name + "$c", false, loader);
            // Method names differ between the OPPO and the OnePlus build.
            instance = card.getMethod("U");
            register = card.getMethod(oppo ? "h0" : "g0", String.class, info);
            start = card.getMethod(oppo ? "o0" : "n0", Context.class, boolean.class, String.class);
            percent = card.getMethod(oppo ? "W0" : "V0", Context.class, String.class, int.class);
            complete = card.getMethod(oppo ? "B0" : "A0", Context.class, String.class);
            fail = card.getMethod(oppo ? "P0" : "O0", Context.class, String.class);
            canceled = card.getMethod(oppo ? "w0" : "v0", String.class, Context.class);
            cancelFromCard = card.getMethod("J", String.class);
            data = info.getConstructors()[0];
            if (data.getParameterTypes().length != 7) throw new NoSuchMethodException("card data");
        }

        void begin(Context context, Object device, String label, int files) {
            app = context;
            id = PREFIX + UUID.randomUUID();
            shown = 0;
            cancelled = false;
            heard = SystemClock.elapsedRealtime();
            try {
                Object card = instance.invoke(null);
                register.invoke(card, id, data.newInstance("", label, "", "", "", files, device));
                start.invoke(card, app, false, id);
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "live alert not shown", t);
            }
            main.removeCallbacks(poll);
            main.postDelayed(poll, 800);
        }

        void cancel() {
            cancelled = true;
            send(app, bridge("cancel"));
        }

        private void update(Bundle state) throws Exception {
            if (id == null) return;
            int now = state.getInt("txState", 0);
            if (now == 0) return;
            heard = SystemClock.elapsedRealtime();
            if (now == RUNNING) {
                int done = state.getInt("txPermille", -1) / 10;
                if (done > shown) {
                    shown = done;
                    percent.invoke(instance.invoke(null), app, id, done);
                }
            } else {
                finish(now == SENT ? complete : cancelled ? canceled : fail);
            }
        }

        private void finish(Method result) {
            try {
                Object card = instance.invoke(null);
                if (result == canceled) result.invoke(card, id, app);
                else result.invoke(card, app, id);
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "live alert not finished", t);
            }
            id = null;
            main.removeCallbacks(poll);
        }
    }

    /** Round device picture in the style of Share's avatars. */
    private static final class Avatar extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String text;

        Avatar(String kind) {
            text = kind.startsWith("Mac") ? "Mac" : kind.startsWith("iPad") ? "iPad" : "iPhone";
        }

        @Override
        public void draw(Canvas canvas) {
            float x = getBounds().exactCenterX();
            float y = getBounds().exactCenterY();
            float radius = Math.min(getBounds().width(), getBounds().height()) / 2f;
            paint.setColor(Color.rgb(10, 132, 255));
            canvas.drawCircle(x, y, radius, paint);
            paint.setColor(Color.WHITE);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(radius * 0.5f);
            canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
            paint.setColorFilter(filter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // ---------------------------------------------------------------- bridge

    private static Intent bridge(String command) {
        Intent intent = new Intent();
        intent.setClassName(TARGET, TARGET + ".ShareBridgeReceiver");
        intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        intent.putExtra("cmd", command);
        return intent;
    }

    private void send(Context context, Intent intent) {
        try {
            context.sendBroadcast(intent, null,
                    BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "bridge command failed", t);
        }
    }

    private boolean forward(Activity activity, String targetKey, String targetLabel, boolean ownAlert) {
        try {
            Intent source = activity.getIntent();
            ArrayList<Uri> uris = collect(source);
            CharSequence text = source.getCharSequenceExtra(Intent.EXTRA_TEXT);
            Bundle extras = source.getExtras();
            log(Log.INFO, TAG, "action=" + source.getAction() + " files=" + uris.size()
                    + " extras=" + (extras == null ? "none" : extras.keySet()));
            if (uris.isEmpty() && text == null) {
                Toast.makeText(activity, "AirDrop: keine Dateien gefunden", Toast.LENGTH_LONG).show();
                return false;
            }
            Intent send = new Intent(uris.size() > 1 ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
            send.setClassName(TARGET, TARGET + ".SendActivity");
            send.putExtra("oshare.target.key", targetKey);
            send.putExtra("oshare.target.label", targetLabel);
            // OPAirDrop stays invisible; this screen shows the progress.
            send.putExtra("oshare.headless", true);
            // Share shows the live alert, so OPAirDrop keeps its own one back.
            send.putExtra("oshare.ownalert", ownAlert);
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
            return true;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "handover failed", t);
            Toast.makeText(activity, "AirDrop: " + t.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
            return false;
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
