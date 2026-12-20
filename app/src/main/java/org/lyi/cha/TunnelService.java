package org.lyi.cha;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 前台服务：托管所有正在运行的 cloudflared 子进程，
 * 通过常驻通知 + 部分唤醒锁保活。
 */
public class TunnelService extends Service {
    public static final String ACTION_START = "org.lyi.cha.action.START";
    public static final String ACTION_STOP = "org.lyi.cha.action.STOP";
    public static final String ACTION_STOP_ALL = "org.lyi.cha.action.STOP_ALL";
    public static final String EXTRA_ID = "tunnel_id";

    private static final String CHANNEL_ID = "tunnels";
    private static final int NOTIF_ID = 1;
    private static final int MAX_LOG_LINES = 300;

    public interface Listener {
        void onStateChanged(String tunnelId);
    }

    private static final Map<String, Process> processes = new ConcurrentHashMap<>();
    /** 已被用户停止、但仍在优雅退出宽限期内的旧进程；它们可能仍占用着本地端口 */
    private static final Map<String, Process> stopping = new ConcurrentHashMap<>();
    /** 正在等待旧进程退出后再启动的隧道 */
    private static final Map<String, Runnable> pendingStarts = new ConcurrentHashMap<>();
    private static final Map<String, ArrayDeque<String>> logs = new ConcurrentHashMap<>();
    private static final Map<String, String> descriptions = new ConcurrentHashMap<>();
    private static volatile Listener listener;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    /** 服务处于前台（通知有效）期间为 true；停止后禁止再发布通知，避免残留通知 */
    private volatile boolean active;
    /** 最近一次 onStartCommand 的 startId，仅在主线程访问 */
    private int lastStartId;

    // ------------------------------------------------------------ 静态 API（供 Activity 调用）

    public static void setListener(Listener l) {
        listener = l;
    }

    public static boolean isRunning(String id) {
        Process p = processes.get(id);
        return (p != null && p.isAlive()) || pendingStarts.containsKey(id);
    }

    public static int runningCount() {
        int n = 0;
        for (Process p : processes.values()) if (p.isAlive()) n++;
        return n;
    }

    public static String getLog(String id) {
        ArrayDeque<String> q = logs.get(id);
        if (q == null) return "";
        synchronized (q) {
            return TextUtils.join("\n", q);
        }
    }

    public static void start(Context c, Tunnel t) {
        Intent i = new Intent(c, TunnelService.class).setAction(ACTION_START).putExtra(EXTRA_ID, t.id);
        ContextCompat.startForegroundService(c, i);
    }

    public static void stop(Context c, String id) {
        Intent i = new Intent(c, TunnelService.class).setAction(ACTION_STOP).putExtra(EXTRA_ID, id);
        ContextCompat.startForegroundService(c, i);
    }

    // ------------------------------------------------------------ 生命周期

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        active = true;
        startForeground(NOTIF_ID, buildNotification());
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "cftunnel:tunnels");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        String action = intent != null ? intent.getAction() : null;
        if (action != null) {
            String id = intent.getStringExtra(EXTRA_ID);
            switch (action) {
                case ACTION_START: {
                    Tunnel t = new TunnelStore(this).find(id);
                    if (t != null) startTunnel(t);
                    break;
                }
                case ACTION_STOP:
                    stopTunnel(id);
                    break;
                case ACTION_STOP_ALL:
                    stopAll();
                    break;
            }
        }
        active = true;
        startForeground(NOTIF_ID, buildNotification());
        stopIfIdle();
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        active = false;
        for (Runnable start : pendingStarts.values()) main.removeCallbacks(start);
        pendingStarts.clear();
        for (Map.Entry<String, Process> e : processes.entrySet()) {
            stopping.put(e.getKey(), e.getValue());
            terminate(e.getValue());
            appendLog(e.getKey(), "[服务销毁] 隧道已停止");
        }
        processes.clear();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    // ------------------------------------------------------------ 进程管理

    private static Runnable takePendingStart(String id) {
        Runnable start = pendingStarts.remove(id);
        if (start != null) main.removeCallbacks(start);
        return start;
    }

    private void startTunnel(Tunnel t) {
        Process current = processes.get(t.id);
        if (current != null && current.isAlive()) return;
        if (pendingStarts.containsKey(t.id)) return;

        // 旧进程的读线程收尾后立即重启；十秒后仍未收尾则取消。
        // 回调归请求重启的服务实例所有，旧进程退出时原服务可能已经销毁。
        if (current != null || stopping.containsKey(t.id)) {
            Runnable resume = () -> {
                pendingStarts.remove(t.id);
                if (processes.containsKey(t.id) || stopping.containsKey(t.id)) {
                    appendLog(t.id, "[错误] 旧的 cloudflared 进程迟迟未退出，已取消启动");
                    notifyChanged(t.id);
                } else {
                    startTunnel(t);
                }
                updateNotification();
                stopIfIdle();
            };
            pendingStarts.put(t.id, resume);
            main.postDelayed(resume, 10_000);
            notifyChanged(t.id);
            return;
        }

        ArrayDeque<String> q = logs.computeIfAbsent(t.id, k -> new ArrayDeque<>());
        synchronized (q) {
            q.clear();
        }

        File bin = new CloudflaredManager(this).getActiveBinary();
        if (bin == null) {
            appendLog(t.id, "[错误] 尚未安装 cloudflared，请先在应用内下载");
            notifyChanged(t.id);
            return;
        }

        // 兼容旧版本保存的数据：含下划线、IP 地址或 URL 形式的主机名在这里统一规范化/拦截
        String host = HostnameUtil.normalize(t.hostname);
        if (host == null) {
            appendLog(t.id, "[错误] 主机名无效或为 IP 地址（cloudflared 不支持）：" + t.hostname);
            notifyChanged(t.id);
            return;
        }

        List<String> cmd = Arrays.asList(
                bin.getAbsolutePath(), "access", "tcp",
                "--hostname", host,
                "--url", t.localAddress());
        appendLog(t.id, "$ " + TextUtils.join(" ", cmd));

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            pb.directory(getFilesDir());
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
            pb.environment().put("NO_AUTOUPDATE", "true");
            final Process p = pb.start();
            processes.put(t.id, p);
            descriptions.put(t.id, t.name + "  →  " + t.localAddress());

            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) appendLog(t.id, line);
                } catch (IOException ignored) {
                }
                int code = -1;
                try {
                    code = p.waitFor();
                } catch (InterruptedException ignored) {
                }
                appendLog(t.id, "[退出] cloudflared 进程已结束，退出码 " + code);
                // 与 stopTunnel 在主线程串行移交进程，避免退出清理早于 stopping.put。
                main.post(() -> {
                    processes.remove(t.id, p);
                    stopping.remove(t.id, p);
                    descriptions.remove(t.id);
                    Runnable resume = takePendingStart(t.id);
                    if (resume != null) {
                        resume.run();
                        return;
                    }
                    notifyChanged(t.id);
                    if (!active) return;
                    updateNotification();
                    stopIfIdle();
                });
            }, "cf-reader-" + t.port);
            reader.setDaemon(true);
            reader.start();
        } catch (IOException e) {
            appendLog(t.id, "[错误] 启动失败: " + e.getMessage());
            processes.remove(t.id);
        }
        notifyChanged(t.id);
    }

    private void stopTunnel(String id) {
        if (id == null) return;
        takePendingStart(id);
        Process p = processes.remove(id);
        if (p != null) {
            stopping.put(id, p);
            terminate(p);
            appendLog(id, "[停止] 用户已停止隧道");
        }
        notifyChanged(id);
    }

    /** 先发 SIGTERM，3 秒内未退出则强制结束，避免残留进程继续占用本地端口 */
    private static void terminate(final Process p) {
        p.destroy();
        Thread t = new Thread(() -> {
            try {
                if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
            } catch (InterruptedException e) {
                p.destroyForcibly();
            }
        }, "cf-kill");
        t.setDaemon(true);
        t.start();
    }

    private void stopAll() {
        List<String> ids = new ArrayList<>(processes.keySet());
        ids.addAll(pendingStarts.keySet());
        for (String id : ids) stopTunnel(id);
    }

    private void stopIfIdle() {
        if (!processes.isEmpty() || !pendingStarts.isEmpty()) return;
        // 带 startId 停止：若期间又收到了新的启动请求则不会停止，避免丢失该请求
        if (stopSelfResult(lastStartId)) {
            active = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    private static void appendLog(String id, String line) {
        ArrayDeque<String> q = logs.computeIfAbsent(id, k -> new ArrayDeque<>());
        synchronized (q) {
            q.addLast(line);
            while (q.size() > MAX_LOG_LINES) q.pollFirst();
        }
    }

    private static void notifyChanged(String id) {
        Listener l = listener;
        if (l != null) l.onStateChanged(id);
    }

    // ------------------------------------------------------------ 通知

    private void createChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("显示正在运行的 Cloudflare TCP 隧道");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        int n = runningCount();
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Process> e : processes.entrySet()) {
            if (!e.getValue().isAlive()) continue;
            if (sb.length() > 0) sb.append('\n');
            String d = descriptions.get(e.getKey());
            sb.append(d != null ? d : e.getKey());
        }
        String text = n == 0 ? "没有正在运行的隧道" : sb.toString();

        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags);
        PendingIntent stopAll = PendingIntent.getService(this, 1,
                new Intent(this, TunnelService.class).setAction(ACTION_STOP_ALL), flags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_tunnel)
                .setContentTitle(n == 0 ? getString(R.string.app_name) : n + " 个隧道运行中")
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .addAction(0, "全部停止", stopAll)
                .build();
    }

    private void updateNotification() {
        if (!active) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification());
    }
}
