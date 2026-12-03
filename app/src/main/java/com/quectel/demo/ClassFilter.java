package com.quectel.demo;

/**
 * COCO 80 类的分组过滤，供设置页的「只看人/车/动物」使用。
 */
final class ClassFilter {

    private ClassFilter() {
    }

    static boolean accept(int filter, int classId) {
        switch (filter) {
            case SettingsStore.FILTER_PERSON:
                return classId == 0;
            case SettingsStore.FILTER_VEHICLE:
                // bicycle / car / motorcycle / bus / train / truck
                return classId == 1 || classId == 2 || classId == 3
                        || classId == 5 || classId == 6 || classId == 7;
            case SettingsStore.FILTER_ANIMAL:
                // bird .. giraffe
                return classId >= 14 && classId <= 23;
            default:
                return true;
        }
    }
}
