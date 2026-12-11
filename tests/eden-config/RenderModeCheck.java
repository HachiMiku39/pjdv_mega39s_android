import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import org.pjdv.android.GameRenderMode;

/** Runs the compiled launcher settings adapter without touching device preferences. */
public final class RenderModeCheck {
    public static void main(String[] args) {
        Map<String,Object> store = new HashMap<>();
        SharedPreferences.Editor editor = (SharedPreferences.Editor) Proxy.newProxyInstance(
            RenderModeCheck.class.getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class},
            (proxy, method, input) -> switch (method.getName()) {
                case "putString" -> { store.put((String) input[0], input[1]); yield proxy; }
                case "apply" -> null;
                default -> throw new AssertionError(method);
            });
        SharedPreferences settings = (SharedPreferences) Proxy.newProxyInstance(
            RenderModeCheck.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
            (proxy, method, input) -> switch (method.getName()) {
                case "getString", "getInt" -> store.getOrDefault(input[0], input[1]);
                case "edit" -> editor;
                default -> throw new AssertionError(method);
            });
        assert GameRenderMode.Companion.read(settings) == GameRenderMode.P720_60;
        store.put("output_height", 1080);
        assert GameRenderMode.Companion.read(settings) == GameRenderMode.P1080_60;
        var combinations = new HashSet<String>();
        for (var mode : GameRenderMode.values()) {
            mode.save(settings);
            assert GameRenderMode.Companion.read(settings) == mode;
            assert mode.getExperimental() == (mode == GameRenderMode.P1080_60);
            assert mode.getOutputHeight() == (mode.getHeight() == 0 ? 720 : mode.getHeight());
            assert combinations.add(mode.getHeight() + "/" + mode.getFps());
        }
        assert combinations.size() == 6;
        for (var mode : new GameRenderMode[]{GameRenderMode.P720_30, GameRenderMode.P720_60}) {
            assert mode.presentationHeight(1920, 1080) == 1080;
            assert mode.presentationHeight(2184, 1229) == 1080;
            assert mode.presentationHeight(1600, 900) == 900;
            assert mode.presentationHeight(1280, 720) == 720;
            assert mode.presentationHeight(960, 540) == 720;
            assert mode.presentationHeight(1920, 845) == 837;
        }
        assert GameRenderMode.NATIVE_60.presentationHeight(1920, 1080) == 720;
        assert GameRenderMode.P1080_60.presentationHeight(1280, 720) == 1080;
        store.put("render_mode", "UNKNOWN");
        store.put("output_height", 720);
        assert GameRenderMode.Companion.read(settings) == GameRenderMode.P720_60;
        System.out.println("All six selections, legacy values, broken IDs and reload passed");
    }
}
