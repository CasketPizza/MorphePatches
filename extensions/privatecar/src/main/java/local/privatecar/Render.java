package local.privatecar;

import android.content.Context;
import android.content.SharedPreferences;
import com.waze.copilot.data.ab;
import com.waze.jni.protos.copilot.data.CarRenderingInfo;
import com.waze.jni.protos.copilot.data.LightingRenderingInfo;
import java.io.File;

public final class Render {
    static final String MODEL = "obj", TEXTURE = "png";
    private static Context app;
    private static ab dispatcher;
    private static CarRenderingInfo original;

    public static synchronized void init(Context context) {
        app = context.getApplicationContext();
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("local.privatecar.v1", Context.MODE_PRIVATE);
    }

    static File directory(Context context) {
        return new File(context.getFilesDir().getParentFile(), "waze/skins/default/cars");
    }

    static File asset(Context context, String type) {
        return new File(directory(context), prefs(context).getString(type, ""));
    }

    static boolean ready(Context c) {
        return asset(c, MODEL).isFile() && asset(c, TEXTURE).isFile();
    }

    static String percent(SharedPreferences p) {
        return p.getString("sizePercent", Integer.toString(p.getInt("size", 100)));
    }

    public static synchronized CarRenderingInfo select(ab manager, CarRenderingInfo stock) {
        dispatcher = manager;
        original = stock;
        return current();
    }

    static synchronized void refresh() {
        // Use the same dispatcher as Waze; never write to its car choice or sync state.
        if (dispatcher != null && original != null) dispatcher.a(current());
    }

    private static CarRenderingInfo current() {
        try {
            if (app == null || !ready(app)) return original;
            SharedPreferences p = prefs(app);
            if (!p.getBoolean("enabled", false)) return original;
            String obj = p.getString(MODEL, "");
            String png = p.getString(TEXTURE, "");
            String texture = "cars/" + png.substring(0, png.length() - 4);
            float scale = CarSize.scale(percent(p));
            if (!Float.isFinite(scale)) scale = 2.5f;
            LightingRenderingInfo light = (LightingRenderingInfo) LightingRenderingInfo.newBuilder()
                    .setAmbientIntensity(0.85f).setDiffuseIntensity(0.35f).build();
            return (CarRenderingInfo) CarRenderingInfo.newBuilder()
                    .setCarName("pc_" + obj.substring(3, 15) + png.substring(3, 15) + "_" + Integer.toHexString(Float.floatToIntBits(scale)))
                    .setModelFileName("cars/" + obj)
                    .setNormalTextureFilePath(texture).setShareTextureFilePath(texture)
                    .setTaxiTextureFilePath(texture).setScale(scale)
                    .setLightingInfo(light).build();
        } catch (RuntimeException | LinkageError failure) {
            return original;
        }
    }
}
