package com.bachdathan.r1y.util;

import android.app.ActivityManager;
import android.content.Context;
import android.media.AudioManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.List;

/**
 * Đọc tài nguyên hệ thống của loa (RAM / CPU) và tìm xem tiến trình nào đang
 * chiếm loa.
 *
 * Học từ app "Loa R1 Smart Control" của cộng đồng (vn.r1.smartcontrol), bản 2.0.0:
 * app đó đọc thẳng `/proc/meminfo` + `/proc/stat` để vẽ RAM/CPU trên điện thoại,
 * và có nút "Reboot loa" — nghĩa là ROM R1 cho phép đọc những file này từ app
 * thường, không cần root.
 *
 * Vì sao R1-Y cần: ca "báo đang phát mà im" thường KHÔNG phải lỗi codec mà là
 * **app gốc Phicomm (Unisound) đang giữ card âm thanh**. Nhìn thấy tiến trình đó
 * còn sống là biết ngay phải tắt nó, thay vì mò link với codec.
 */
public final class SystemStats {

    private static final String TAG = "SystemStats";

    /** Tiến trình hay tranh loa/mic trên R1 — xếp theo mức nguy hiểm. */
    public static final String[] RIVALS = {
        "com.phicomm.speaker.device",      // Unisound: giữ 4-mic + DAC
        "com.phicomm.speaker.player",      // trình phát gốc (DLNA/AirPlay)
        "com.phicomm.speaker.airskill",
        "com.phicomm.speaker.exceptionreporter",
        "com.unisound",
        "com.dourok",
        "info.dourok",
    };

    private SystemStats() { }

    /** RAM + CPU + tiến trình đang chiếm loa. Không ném lỗi. */
    public static JSONObject snapshot(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            long memTotal = 0, memAvail = 0, memFree = 0;
            BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    String[] p = line.split("\\s+");
                    if (p.length < 2) continue;
                    long kb;
                    try {
                        kb = Long.parseLong(p[1]);
                    } catch (Exception e) {
                        continue;
                    }
                    if (line.startsWith("MemTotal")) memTotal = kb;
                    else if (line.startsWith("MemAvailable")) memAvail = kb;
                    else if (line.startsWith("MemFree")) memFree = kb;
                }
            } finally {
                try { r.close(); } catch (Throwable ignored) { }
            }
            long used = memTotal - (memAvail > 0 ? memAvail : memFree);
            o.put("memTotalMb", memTotal / 1024);
            o.put("memAvailMb", (memAvail > 0 ? memAvail : memFree) / 1024);
            o.put("memUsedMb", used / 1024);
            o.put("memUsedPct", memTotal > 0 ? (int) (used * 100 / memTotal) : -1);
        } catch (Throwable t) {
            Log.w(TAG, "Đọc /proc/meminfo lỗi: " + t);
        }

        try {
            o.put("cpuPct", cpuPercent());
        } catch (Throwable ignored) { }

        try {
            // Tiến trình nào của Phicomm/Unisound còn chạy = còn tranh loa.
            ActivityManager am =
                (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            JSONArray alive = new JSONArray();
            if (procs != null) {
                for (ActivityManager.RunningAppProcessInfo p : procs) {
                    if (p == null || p.processName == null) continue;
                    for (String rival : RIVALS) {
                        if (p.processName.startsWith(rival)) {
                            JSONObject e = new JSONObject();
                            e.put("name", p.processName);
                            e.put("pid", p.pid);
                            alive.put(e);
                            break;
                        }
                    }
                }
            }
            o.put("rivals", alive);
            o.put("rivalCount", alive.length());

            // Tiến trình của chính app (để biết nó có bị hệ thống đẩy ra không)
            o.put("selfPid", android.os.Process.myPid());
        } catch (Throwable ignored) { }

        try {
            AudioManager am =
                (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            // isMusicActive() = có ai đó đang ghi ra loa ngay lúc này.
            o.put("musicActive", am.isMusicActive());
        } catch (Throwable ignored) { }

        return o;
    }

    /** Tỉ lệ CPU dùng (%) — đọc 2 lần /proc/stat cách nhau 250 ms. */
    public static int cpuPercent() {
        long[] a = cpuSample();
        if (a == null) return -1;
        try {
            Thread.sleep(250);
        } catch (InterruptedException ignored) { }
        long[] b = cpuSample();
        if (b == null) return -1;
        long idle = b[0] - a[0];
        long total = b[1] - a[1];
        if (total <= 0) return -1;
        int pct = (int) ((total - idle) * 100 / total);
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        return pct;
    }

    /** {idle, total} từ dòng "cpu " đầu tiên của /proc/stat. */
    private static long[] cpuSample() {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader("/proc/stat"));
            String line = r.readLine();
            if (line == null || !line.startsWith("cpu")) return null;
            String[] p = line.trim().split("\\s+");
            long total = 0, idle = 0;
            for (int i = 1; i < p.length; i++) {
                long v;
                try {
                    v = Long.parseLong(p[i]);
                } catch (Exception e) {
                    continue;
                }
                total += v;
                if (i == 4 || i == 5) idle += v;   // idle + iowait
            }
            return new long[]{idle, total};
        } catch (Throwable t) {
            return null;
        } finally {
            if (r != null) {
                try { r.close(); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * Giải phóng loa: bảo hệ thống dừng các app Phicomm gốc đang giữ card âm thanh.
     *
     * Chỉ dùng killBackgroundProcesses (không cần root) — nếu ROM chặn thì trả về
     * danh sách còn sống để người dùng biết phải rút điện loa.
     */
    public static JSONObject freeSpeaker(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            ActivityManager am =
                (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            JSONArray tried = new JSONArray();
            for (String rival : RIVALS) {
                try {
                    am.killBackgroundProcesses(rival);
                    tried.put(rival);
                } catch (Throwable ignored) { }
            }
            o.put("ok", true);
            o.put("tried", tried);
            // Đọc lại sau 1.5 s để biết app nào vẫn sống (không kill được).
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) { }
            JSONObject after = snapshot(ctx);
            int left = after.optInt("rivalCount", 0);
            o.put("left", left);
            o.put("rivals", after.optJSONArray("rivals"));
            o.put("message", left == 0
                ? "Đã dừng các app Phicomm đang giữ loa. Bấm Phát lại bài để nghe."
                : "Còn " + left + " tiến trình Phicomm không dừng được (ROM chặn). "
                  + "Rút điện loa rồi cắm lại là cách chắc chắn nhất.");
        } catch (Throwable t) {
            try {
                o.put("ok", false);
                o.put("error", String.valueOf(t.getMessage()));
            } catch (Exception ignored) { }
        }
        return o;
    }
}
