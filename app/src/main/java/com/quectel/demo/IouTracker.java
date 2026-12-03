package com.quectel.demo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 IoU 跟踪：把本帧检测框和上一帧的轨迹按 IoU 贪心匹配，命中就沿用旧 id。
 * 轨迹要先连续命中 MIN_HITS 帧才确认并发号，连续 MAX_MISSES 帧没匹配上才判定离开，
 * 这样单帧误检不会消耗 id，短暂丢检也不会让 id 跳变；离开的 id 会被回收复用，
 * 所以编号一直保持在「同时在线的目标数」这个量级。
 *
 * 另带一个画面中线越线统计：目标中心从上往下穿过记为「进」，从下往上记为「出」。
 * 越线后要离开判定线一段距离才重新武装，避免目标停在线上抖动导致重复计数，
 * 同时保证同一目标来回穿越能分别记进/出。
 *
 * 只在推理线程调用；输出的 Track 是快照，可跨线程使用。
 */
public class IouTracker {

    private static final float IOU_THRESHOLD = 0.3f;
    /** 连续命中多少帧才确认成正式目标（30fps 下约 1~2 帧，几乎无感） */
    private static final int MIN_HITS = 2;
    /** 允许连续丢失多少帧（30fps 下约 250ms），避免检测抖动打断同一个 id */
    private static final int MAX_MISSES = 8;
    /** 越线判定线在画面高度的位置 */
    private static final float LINE_RATIO = 0.5f;
    /** 越线后离判定线多远才允许再次计数（画面高度比例） */
    private static final float REARM_RATIO = 0.08f;

    /** 本帧跟踪结果。 */
    public static final class Result {
        /** 本帧有检测命中的轨迹，用于画框 */
        public final List<Track> active;
        /** 本帧新出现的目标 */
        public final List<Track> appeared;
        /** 本帧判定离开的目标 */
        public final List<Track> disappeared;
        /** 本帧由进方向越线的目标 */
        public final List<Track> crossedIn;
        /** 本帧由出方向越线的目标 */
        public final List<Track> crossedOut;
        /** 在线目标按类别计数 */
        public final Map<String, Integer> counts;
        /** 在线目标总数 */
        public final int online;
        /** 累计进/出数量（自 reset 起） */
        public final int totalIn;
        public final int totalOut;

        Result(List<Track> active, List<Track> appeared, List<Track> disappeared,
               List<Track> crossedIn, List<Track> crossedOut,
               Map<String, Integer> counts, int online, int totalIn, int totalOut) {
            this.active = active;
            this.appeared = appeared;
            this.disappeared = disappeared;
            this.crossedIn = crossedIn;
            this.crossedOut = crossedOut;
            this.counts = counts;
            this.online = online;
            this.totalIn = totalIn;
            this.totalOut = totalOut;
        }
    }

    /** 内部可变状态，不对外暴露。id 为 0 表示还没确认（不给 id、不画、不计数）。 */
    private static final class TrackState {
        int id;
        Detection detection;
        int misses;
        int hits;
        /** 上一帧的中心 y，用于越线判断 */
        float lastCenterY;
        /** 已离开判定线足够远，可以接受下一次越线 */
        boolean armed = true;

        TrackState(Detection detection) {
            this.detection = detection;
            this.hits = 1;
            this.lastCenterY = centerY(detection);
        }
    }

    private final List<TrackState> states = new ArrayList<>();
    /** 回收的 id：目标离开后编号可以重复使用，id 长期保持在很小的范围内 */
    private final ArrayDeque<Integer> freeIds = new ArrayDeque<>();
    private int nextId = 1;
    private int totalIn;
    private int totalOut;

    /** 相机重启后清空，id 和越线计数都从头开始。 */
    public void reset() {
        states.clear();
        freeIds.clear();
        nextId = 1;
        totalIn = 0;
        totalOut = 0;
    }

    public Result update(List<Detection> detections) {
        return update(detections, 0f, false);
    }

    /**
     * @param frameHeight  检测坐标系的画面高度（像素），<=0 时不做越线统计
     * @param lineCounting 是否启用中线越线统计
     */
    public Result update(List<Detection> detections, float frameHeight, boolean lineCounting) {
        // 每帧新建结果列表：上一帧的列表会交给 UI 线程绘制，不能复用
        List<Track> active = new ArrayList<>(detections.size());
        List<Track> appeared = new ArrayList<>();
        List<Track> disappeared = new ArrayList<>();
        List<Track> crossedIn = new ArrayList<>(0);
        List<Track> crossedOut = new ArrayList<>(0);
        boolean countLines = lineCounting && frameHeight > 0f;
        float lineY = frameHeight * LINE_RATIO;

        final int detCount = detections.size();
        final int stateCount = states.size();
        boolean[] stateMatched = new boolean[stateCount];
        boolean[] detMatched = new boolean[detCount];

        // 每轮取当前 IoU 最大的一对，规模只有十几个，直接用扫描代替排序
        for (int round = 0; round < Math.min(stateCount, detCount); round++) {
            int bestState = -1;
            int bestDet = -1;
            float bestIou = IOU_THRESHOLD;
            for (int si = 0; si < stateCount; si++) {
                if (stateMatched[si]) {
                    continue;
                }
                Detection a = states.get(si).detection;
                for (int di = 0; di < detCount; di++) {
                    if (detMatched[di]) {
                        continue;
                    }
                    Detection b = detections.get(di);
                    if (!a.label.equals(b.label)) {
                        continue;
                    }
                    float value = iou(a, b);
                    if (value > bestIou) {
                        bestIou = value;
                        bestState = si;
                        bestDet = di;
                    }
                }
            }
            if (bestState < 0) {
                break;
            }
            stateMatched[bestState] = true;
            detMatched[bestDet] = true;
            TrackState state = states.get(bestState);
            // 上一帧丢检的轨迹可能已经跨过中线，位置不连续就不做越线判断
            boolean continuous = state.misses == 0;
            state.detection = detections.get(bestDet);
            state.misses = 0;
            state.hits++;
            float centerY = centerY(state.detection);
            if (countLines && continuous && state.id != 0) {
                if (!state.armed && Math.abs(centerY - lineY) > frameHeight * REARM_RATIO) {
                    state.armed = true;
                }
                if (state.armed) {
                    if (state.lastCenterY < lineY && centerY >= lineY) {
                        state.armed = false;
                        totalIn++;
                        crossedIn.add(new Track(state.id, state.detection));
                    } else if (state.lastCenterY > lineY && centerY <= lineY) {
                        state.armed = false;
                        totalOut++;
                        crossedOut.add(new Track(state.id, state.detection));
                    }
                }
            }
            state.lastCenterY = centerY;
            // 连续命中 MIN_HITS 帧才确认并发号：单帧闪一下的误检不会占用 id
            if (state.id == 0 && state.hits >= MIN_HITS) {
                state.id = freeIds.isEmpty() ? nextId++ : freeIds.pollFirst();
                appeared.add(new Track(state.id, state.detection));
            }
        }

        // 未命中的旧轨迹：先累计丢失帧数，连续丢失过多才删除（倒序遍历便于移除）
        for (int si = stateCount - 1; si >= 0; si--) {
            TrackState state = states.get(si);
            if (stateMatched[si]) {
                if (state.id != 0) {
                    active.add(new Track(state.id, state.detection));
                }
                continue;
            }
            state.misses++;
            if (state.misses > MAX_MISSES) {
                states.remove(si);
                if (state.id != 0) {
                    disappeared.add(new Track(state.id, state.detection));
                    freeIds.addFirst(state.id);
                }
            }
        }

        // 未匹配的检测：先作为候选轨迹，确认后才发号
        for (int di = 0; di < detCount; di++) {
            if (detMatched[di]) {
                continue;
            }
            states.add(new TrackState(detections.get(di)));
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        int online = 0;
        for (TrackState state : states) {
            if (state.id == 0) {
                continue;
            }
            String label = state.detection.label;
            Integer count = counts.get(label);
            counts.put(label, count == null ? 1 : count + 1);
            online++;
        }
        return new Result(active, appeared, disappeared, crossedIn, crossedOut,
                counts, online, totalIn, totalOut);
    }

    private static float centerY(Detection detection) {
        return (detection.top + detection.bottom) * 0.5f;
    }

    private static float iou(Detection a, Detection b) {
        float left = Math.max(a.left, b.left);
        float top = Math.max(a.top, b.top);
        float right = Math.min(a.right, b.right);
        float bottom = Math.min(a.bottom, b.bottom);
        float interW = right - left;
        float interH = bottom - top;
        if (interW <= 0f || interH <= 0f) {
            return 0f;
        }
        float inter = interW * interH;
        float union = (a.right - a.left) * (a.bottom - a.top)
                + (b.right - b.left) * (b.bottom - b.top) - inter;
        return union <= 0f ? 0f : inter / union;
    }
}
