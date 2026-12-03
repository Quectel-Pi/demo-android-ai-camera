package com.quectel.demo;

import android.content.Context;
import android.content.res.Configuration;

import java.util.Locale;

/**
 * 应用内语言切换：空串跟随系统，zh 中文，en 英文。
 * 通过 attachBaseContext 包装资源上下文，切换后重启任务即可生效。
 */
final class LocaleHelper {

    static final String SYSTEM = "";
    static final String CHINESE = "zh";
    static final String ENGLISH = "en";

    private LocaleHelper() {
    }

    static Context wrap(Context base) {
        String language = SettingsStore.language(base);
        if (language.isEmpty()) {
            return base;
        }
        Locale locale = new Locale(language);
        Locale.setDefault(locale);
        Configuration configuration =
                new Configuration(base.getResources().getConfiguration());
        configuration.setLocale(locale);
        return base.createConfigurationContext(configuration);
    }
}
