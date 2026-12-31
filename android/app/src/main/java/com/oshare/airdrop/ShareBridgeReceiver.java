package com.oshare.airdrop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.SystemClock;

import com.oshare.airdrop.net.HotspotState;
import com.oshare.airdrop.net.PeerNames;
import com.oshare.airdrop.net.Peers;
import com.oshare.airdrop.net.RadioSession;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.send.OshareIdentity;
import com.oshare.airdrop.send.SendPipeline;
import com.oshare.airdrop.send.SendSession;
import com.oshare.airdrop.ui.SettingsFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets OnePlus/OPPO Share list nearby AirDrop devices. Share sends a heartbeat broadcast carrying a
 * Messenger; discovery runs while heartbeats arrive. A broadcast works without package visibility.
 */
public final class ShareBridgeReceiver extends BroadcastReceiver {
    public static final String EXTRA_TARGET_KEY = "oshare.target.key";
    public static final String EXTRA_TARGET_LABEL = "oshare.target.label";

    private static final String TAG = "OPAirDrop";
    private static final long HOLD_MS = 3_000L;
    private static final long LEASE_MS = 12_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Host host;
    /** The send page that Share started; it reports what happens to the transfer. */
    private static SendActivity page;
    private static Bundle lastList = new Bundle();
    private static String txKey;
    private static String txLine;
    private static int txPermille = -1;
    private static int txState;
    private static long txEnded;
    private static final int RUNNING = 1;
    private static final int SENT = 2;
    private static final int FAILED = 3;
    private static final long RESULT_MS = 8_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        String sender = getSentFromPackage();
        if (!"com.oneplus.oshare".equals(sender) && !"com.coloros.oshare".equals(sender)) {
            Log.w(TAG, "share-bridge| rejected sender " + sender);
            return;
        }
        String cmd = intent.getStringExtra("cmd");
        if ("stop".equals(cmd)) {
            stopHost();
            return;
        }
        if ("receive".equals(cmd)) {
            receive(context.getApplicationContext(), intent.getBooleanExtra("on", false));
            return;
        }
        if ("cancel".equals(cmd)) {
            if (page != null) {
                page.cancelFromShare();
            }
            return;
        }
        Bundle extras = intent.getExtras();
        IBinder binder = extras == null ? null : extras.getBinder("client");
        if (binder == null) {
            return;
        }
        if ("status".equals(cmd)) {
            reply(new Messenger(binder), new Bundle());
            return;
        }
        if (txState != 0 && txState != RUNNING
                && SystemClock.elapsedRealtime() - txEnded > RESULT_MS) {
            txState = 0;
            txKey = null;
        }
        if (txState != 0) {
            // A second discovery would disturb the transfer, so answer with the last list.
            reply(new Messenger(binder), new Bundle(lastList));
            return;
        }
        if (host == null) {
            host = new Host(context.getApplicationContext());
            host.start();
        }
        host.ping(new Messenger(binder));
        PendingResult pending = goAsync();
        MAIN.postDelayed(pending::finish, HOLD_MS);
    }

    /** Follows the visibility switch of OnePlus/OPPO Share. */
    private static void receive(Context app, boolean on) {
        android.content.SharedPreferences prefs = app.getSharedPreferences("share_bridge", 0);
        if (on) {
            if (!ReceiveService.manual(app)) {
                prefs.edit().putBoolean("receive", true).apply();
                ReceiveService.enable(app, ReceiveService.DEFAULT_WINDOW_MINUTES);
                ReceiveService.poke(app);
                AirdropTile.refresh(app);
                Log.i(TAG, "share-bridge| receiving on");
            }
        } else if (prefs.getBoolean("receive", false)) {
            prefs.edit().putBoolean("receive", false).apply();
            ReceiveService.setManual(app, false);
            ReceiveService.apply(app);
            AirdropTile.refresh(app);
            Log.i(TAG, "share-bridge| receiving off");
        }
    }

    static void sendStarted(SendActivity from, String key) {
        page = from;
        txKey = key;
        txLine = null;
        txPermille = -1;
        txState = RUNNING;
    }

    static void sendLine(String line) {
        if (txState == RUNNING) {
            txLine = line;
        }
    }

    static void sendProgress(int permille) {
        if (txState == RUNNING) {
            txPermille = permille;
        }
    }

    static void sendFinished(boolean ok, String line) {
        if (txState != RUNNING) {
            return;
        }
        txState = ok ? SENT : FAILED;
        txLine = line;
        txEnded = SystemClock.elapsedRealtime();
    }

    static void sendPageGone(SendActivity from) {
        if (page == from) {
            page = null;
        }
    }

    private static boolean reply(Messenger to, Bundle data) {
        if (txState != 0) {
            data.putString("txKey", txKey);
            data.putString("txLine", txLine);
            data.putInt("txPermille", txPermille);
            data.putInt("txState", txState);
        }
        Message message = Message.obtain(null, 1);
        message.setData(data);
        try {
            to.send(message);
            return true;
        } catch (android.os.RemoteException gone) {
            return false;
        }
    }

    static void stopHost() {
        if (host != null) {
            host.stop();
            host = null;
        }
    }

    private static final class Host implements Peers.Watcher {
        private final Context app;
        private final Map<String, String> names = new ConcurrentHashMap<>();
        private final Map<String, Long> probed = new ConcurrentHashMap<>();
        private List<Peers.Peer> seen = new ArrayList<>();
        private Peers peers;
        private Messenger client;
        private long lastPing;
        private long lastKnock;
        private boolean stopped;
        private String problem;

        Host(Context app) {
            this.app = app;
        }

        private final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (stopped) {
                    return;
                }
                if (SystemClock.elapsedRealtime() - lastPing > LEASE_MS) {
                    stopHost();
                    return;
                }
                publish();
                MAIN.postDelayed(this, 1_000L);
            }
        };

        void start() {
            Log.i(TAG, "share-bridge| discovery started");
            App.syncLocale(app);
            PeerNames.load(app);
            lastPing = SystemClock.elapsedRealtime();
            if (!HotspotState.active(app)) {
                SendSession.hosted(true);
                RadioSession.setSendActive(app, true);
                peers = new Peers(app, this);
                peers.start();
            }
            MAIN.post(tick);
        }

        void ping(Messenger from) {
            client = from;
            lastPing = SystemClock.elapsedRealtime();
        }

        void stop() {
            stopped = true;
            MAIN.removeCallbacks(tick);
            if (peers != null) {
                peers.stop();
                peers = null;
                SendSession.hosted(false);
                if (!SendSession.pageOpen()) {
                    RadioSession.setSendActive(app, false);
                    if (!ReceiveService.running()) {
                        Native.bleStop();
                    }
                }
            }
            Log.i(TAG, "share-bridge| discovery stopped");
        }

        @Override
        public void onPeers(List<Peers.Peer> list, String why) {
            seen = list;
            problem = why;
        }

        private void knock() {
            long now = SystemClock.elapsedRealtime();
            long gap = seen.isEmpty() ? 2_000L : 8_000L;
            if (now - lastKnock >= gap && !RadioSession.isTransferring()) {
                lastKnock = now;
                Native.bleStop();
                Native.bleAdvertise(app);
            }
        }

        private void publish() {
            ArrayList<String> keys = new ArrayList<>();
            ArrayList<String> labels = new ArrayList<>();
            ArrayList<String> kinds = new ArrayList<>();
            if (peers != null) {
                knock();
                long now = System.currentTimeMillis();
                for (Peers.Peer peer : seen) {
                    if (!peer.connectable()) {
                        continue;
                    }
                    probe(peer, now);
                    String known = names.get(peer.name);
                    if (known == null) {
                        known = PeerNames.get(peer);
                    }
                    if (SendActivity.listed(peer, known, now)) {
                        keys.add(peer.name);
                        labels.add(known == null ? peer.kind() : known);
                        kinds.add(peer.kind());
                    }
                }
            }
            Bundle data = new Bundle();
            data.putStringArrayList("keys", keys);
            data.putStringArrayList("labels", labels);
            data.putStringArrayList("kinds", kinds);
            data.putString("status", peers == null ? "Hotspot ausschalten, um AirDrop zu nutzen" : problem);
            lastList = data;
            if (client != null && !reply(client, new Bundle(data))) {
                stopHost();
            }
        }

        /** Asks the device for its real name, which mDNS does not carry. */
        private void probe(Peers.Peer peer, long now) {
            String key = PeerNames.key(peer);
            if (key == null) {
                return;
            }
            Long tried = probed.get(key);
            if (tried != null && now - tried < 5_000L) {
                return;
            }
            probed.put(key, now);
            AppExecutors.net().execute(() -> {
                try {
                    String settings = new String(
                            Native.loadSettings(SettingsFile.of(app).getAbsolutePath()),
                            java.nio.charset.StandardCharsets.UTF_8);
                    String me = Listener.systemName(app);
                    String id = new IdentityStore(app.getFilesDir()).loadOrCreate(me).senderId();
                    SendPipeline.DiscoverInfo info = SendPipeline.discover(peer, 15_000, 15_000,
                            settings, me, OshareIdentity.modelName(), id);
                    PeerNames.putApple(peer, info.appleCert);
                    if (!info.name.trim().isEmpty()) {
                        long ok = System.currentTimeMillis();
                        peer.serviceDown = false;
                        peer.gone = false;
                        peer.knocks = 0;
                        peer.reknockAt = 0;
                        peer.portAt = ok;
                        peer.seenAt = ok;
                        PeerNames.put(peer, info.name);
                        names.put(peer.name, info.name);
                    }
                } catch (java.net.ConnectException refused) {
                    peer.serviceDown = true;
                } catch (Exception failed) {
                    Log.i(TAG, "share-bridge| name probe failed: " + failed);
                }
            });
        }
    }
}
