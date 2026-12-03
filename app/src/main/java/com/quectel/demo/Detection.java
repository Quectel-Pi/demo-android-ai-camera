package com.quectel.demo;

public class Detection {

    public final float left;
    public final float top;
    public final float right;
    public final float bottom;
    public final float score;
    public final int classId;
    public final String label;

    public Detection(float left, float top, float right, float bottom, float score,
                     int classId, String label) {
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
        this.score = score;
        this.classId = classId;
        this.label = label;
    }
}
