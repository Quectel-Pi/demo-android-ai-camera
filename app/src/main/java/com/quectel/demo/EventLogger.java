package com.quectel.demo;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 结构化事件输出：一行一个 JSON，同时写 logcat（tag AiCamera-events）
 * 和外部文件目录下的 jsonl，方便用 adb 拉取后离线统计。
 */
final class EventLogger {

    private static final String TAG = "AiCamera-events";
    private static final String DIR_NAME = "events";

    private final StringBuilder buffer = new StringBuilder(512);
    private final SimpleDateFormat nameFormat =
            new SimpleDateFormat("MMdd-HHmmss", Locale.US);

    private FileOutputStream stream;
    private File file;
    private long bytes;
    /** 同一进程内复用同一个事件文件（切到设置页再回来不会新开一个） */
    private static File sessionFile;

    /** 事件目录：Android/data/<包名>/files/events */
    static File dir(Context context) {
        return new File(context.getExternalFilesDir(null), DIR_NAME);
    }

    /** 开始写本次会话的事件文件；重复调用无副作用。 */
    synchronized void open(Context context) {
        if (stream != null) {
            return;
        }
        File dir = dir(context);
        if (!dir.exists() && !dir.mkdirs()) {
            Log.e(TAG, "cannot create event dir: " + dir);
            return;
        }
        File target = sessionFile;
        if (target == null) {
            target = new File(dir, "events-" + nameFormat.format(new Date()) + ".jsonl");
            sessionFile = target;
        }
        try {
            stream = new FileOutputStream(target, true);
            file = target;
            bytes = target.length();
        } catch (IOException e) {
            Log.e(TAG, "cannot open event file", e);
        }
    }

    synchronized void close() {
        if (stream == null) {
            return;
        }
        try {
            stream.flush();
            stream.close();
        } catch (IOException e) {
            Log.e(TAG, "close event file failed", e);
        }
        stream = null;
    }

    synchronized File currentFile() {
        return file;
    }

    synchronized long bytes() {
        return bytes;
    }

    void logFrame(int frameIndex, long costMs, float fps, List<Track> tracks) {
        buffer.setLength(0);
        buffer.append("{\"event\":\"frame\",\"frame\":").append(frameIndex)
                .append(",\"ms\":").append(costMs)
                .append(",\"fps\":").append(Math.round(fps))
                .append(",\"tracks\":[");
        for (int i = 0; i < tracks.size(); i++) {
            Track track = tracks.get(i);
            Detection det = track.detection;
            if (i > 0) {
                buffer.append(',');
            }
            buffer.append("{\"id\":").append(track.id)
                    .append(",\"cls\":\"").append(det.label).append('"')
                    .append(",\"score\":").append(Math.round(det.score * 100) / 100f)
                    .append(",\"x\":").append(Math.round(det.left))
                    .append(",\"y\":").append(Math.round(det.top))
                    .append(",\"w\":").append(Math.round(det.right - det.left))
                    .append(",\"h\":").append(Math.round(det.bottom - det.top))
                    .append('}');
        }
        buffer.append("]}");
        write(buffer.toString());
    }

    void logAppear(Track track) {
        write("{\"event\":\"appear\",\"id\":" + track.id
                + ",\"cls\":\"" + track.detection.label + "\"}");
    }

    void logDisappear(Track track) {
        write("{\"event\":\"disappear\",\"id\":" + track.id
                + ",\"cls\":\"" + track.detection.label + "\"}");
    }

    void logCross(Track track, boolean inbound) {
        write("{\"event\":\"cross\",\"dir\":\"" + (inbound ? "in" : "out")
                + "\",\"id\":" + track.id
                + ",\"cls\":\"" + track.detection.label + "\"}");
    }

    void logCounts(int frameIndex, Map<String, Integer> counts, int online,
                   int totalIn, int totalOut) {
        buffer.setLength(0);
        buffer.append("{\"event\":\"counts\",\"frame\":").append(frameIndex)
                .append(",\"online\":").append(online)
                .append(",\"in\":").append(totalIn)
                .append(",\"out\":").append(totalOut)
                .append(",\"counts\":{");
        int index = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (index++ > 0) {
                buffer.append(',');
            }
            buffer.append('"').append(entry.getKey()).append("\":").append(entry.getValue());
        }
        buffer.append("}}");
        write(buffer.toString());
    }

    private synchronized void write(String line) {
        Log.i(TAG, line);
        if (stream == null) {
            return;
        }
        try {
            byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
            stream.write(data);
            stream.flush();
            bytes += data.length;
        } catch (IOException e) {
            Log.e(TAG, "event write failed", e);
            close();
        }
    }
}
