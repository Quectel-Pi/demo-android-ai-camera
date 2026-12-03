package com.quectel.demo;

/**
 * 跟踪目标的不可变快照：稳定的 track id + 本帧检测结果。
 * 推理线程每帧新建一份，可以安全地交给 UI 线程绘制。
 */
public final class Track {

    public final int id;
    public final Detection detection;

    Track(int id, Detection detection) {
        this.id = id;
        this.detection = detection;
    }
}
