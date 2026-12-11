package org.pjdv.android;

import android.content.Context;
import android.content.res.Configuration;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * Cross-process app & game language preference.
 * Defaults to English ("en"). Game language matches the selected app language when supported
 * by Project DIVA MEGA39's JP (ja, zh-Hans, zh-Hant), and falls back to Japanese ("ja") otherwise.
 */
public final class AppLanguagePreference {
    public static final String LANG_EN = "en";
    public static final String LANG_ZH_HANS = "zh-Hans";
    public static final String LANG_ZH_HANT = "zh-Hant";
    public static final String LANG_JA = "ja";

    private static final String FILE_NAME = "app-language.setting";

    private AppLanguagePreference() {}

    public static String read(File filesDir) {
        if (filesDir == null) return LANG_EN;
        File file = new File(filesDir, FILE_NAME);
        if (!file.isFile()) return LANG_EN;
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
            return normalize(raw);
        } catch (IOException ignored) {
            return LANG_EN;
        }
    }

    public static void save(File filesDir, String code) throws IOException {
        if (filesDir == null) return;
        String normalized = normalize(code);
        File file = new File(filesDir, FILE_NAME);
        File tmp = new File(filesDir, FILE_NAME + ".tmp");
        Files.write(tmp.toPath(), (normalized + "\n").getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public static String normalize(String code) {
        if (code == null) return LANG_EN;
        switch (code.trim()) {
            case LANG_ZH_HANS:
            case "zh-CN":
            case "zh":
                return LANG_ZH_HANS;
            case LANG_ZH_HANT:
            case "zh-TW":
            case "zh-HK":
                return LANG_ZH_HANT;
            case LANG_JA:
            case "ja-JP":
                return LANG_JA;
            case LANG_EN:
            default:
                return LANG_EN;
        }
    }

    public static Locale toLocale(String code) {
        switch (normalize(code)) {
            case LANG_ZH_HANS:
                return Locale.SIMPLIFIED_CHINESE;
            case LANG_ZH_HANT:
                return Locale.TRADITIONAL_CHINESE;
            case LANG_JA:
                return Locale.JAPANESE;
            case LANG_EN:
            default:
                return Locale.ENGLISH;
        }
    }

    /**
     * Maps the app language to Project DIVA MEGA39's JP supported language code.
     * Any language not supported by the game (such as English in JP v1.0.9) falls back to Japanese.
     */
    public static String gameLanguage(String appLang) {
        switch (normalize(appLang)) {
            case LANG_ZH_HANS:
                return "zh-Hans";
            case LANG_ZH_HANT:
                return "zh-Hant";
            case LANG_JA:
            case LANG_EN:
            default:
                return "ja";
        }
    }

    /** Switch system language_index for Eden's NativeConfig. */
    public static int switchLanguageIndex(String gameLang) {
        if ("zh-Hant".equals(gameLang)) return 16;
        if ("zh-Hans".equals(gameLang)) return 15;
        return 0; // Japanese fallback
    }

    public static Context wrapContext(Context base) {
        if (base == null) return null;
        String code = read(base.getFilesDir());
        Locale locale = toLocale(code);
        Locale.setDefault(locale);
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.setLocale(locale);
        return base.createConfigurationContext(config);
    }
}
