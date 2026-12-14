package org.ungoogled.waze;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import nl.johninnl.navigation.startup.ProviderSpeech;

/** Runtime overrides for the Waze system voice patch. */
public final class WazeVoicePrompts {
    private static final String ENABLED = "system-voice-enabled";
    private static final String SYSTEM_MODE = "system-tts:";
    private static final String OBSERVED = "used-prompt:";
    private static volatile SharedPreferences preferences;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Set<MediaPlayer> chunkAudio = new HashSet<>();
    private static final Map<String, String> recentRecordings = new ConcurrentHashMap<>();
    private static Context app;
    private static WazePromptCatalog catalog;

    private WazeVoicePrompts() {}

    public static void init(Context context) {
        WazePromptCatalog loaded = new WazePromptCatalog();
        try (InputStreamReader reader = new InputStreamReader(
                context.getAssets().open("res/key_value_tts_strings.txt"), StandardCharsets.UTF_8)) {
            loaded.loadAppText(reader);
        } catch (IOException error) {
            Log.w("WazeVoicePrompts", "Could not read Waze's announcement labels", error);
        }
        try {
            String root = "res/sound/";
            for (String folder : new String[]{root + "common", root + "eng"}) {
                loaded.loadSounds(folder, context.getAssets().list(folder));
            }
            String[] folders = context.getAssets().list("res/sound");
            if (folders != null) {
                for (String folder : folders) {
                    if (folder.equals("common") || folder.equals("eng")) continue;
                    loaded.loadSounds(root + folder, context.getAssets().list(root + folder));
                }
            }
        } catch (IOException error) {
            Log.w("WazeVoicePrompts", "Could not list Waze's bundled sound files", error);
        }
        ProviderSpeech.init(context);
        app = context.getApplicationContext();
        catalog = loaded;
        SharedPreferences prefs = app.getSharedPreferences("waze_system_voice_prompts", Context.MODE_PRIVATE);
        migrateStartDrive(prefs, loaded.forRecording(null, "startdrive"));
        preferences = prefs;
        WazePromptAudio.prune(app, preferences);
    }

    // Previously all ten recordings shared one preference and one audio file.
    private static void migrateStartDrive(SharedPreferences prefs, WazePromptCatalog.Prompt original) {
        if (prefs.getBoolean("split-start-drive", false)) return;
        SharedPreferences.Editor edit = prefs.edit();
        String phrase = customPhrase(prefs, original);
        WazePromptAudio audio = WazePromptAudio.saved(app, prefs, original);
        for (int i = 1; i <= 9; i++) {
            String id = "startdrive" + i;
            if (audio != null) audio.save(edit, id);
            else if (!phrase.isEmpty()) edit.putString(id, phrase);
            if (prefs.getBoolean(SYSTEM_MODE + original.id, false)) edit.putBoolean(SYSTEM_MODE + id, true);
        }
        edit.putBoolean("split-start-drive", true).apply();
    }

    private static boolean isEnabled() {
        SharedPreferences prefs = preferences;
        return prefs != null && prefs.getBoolean(ENABLED, false);
    }

    public static boolean speakChunk(String text, Object completion) {
        SharedPreferences prefs = preferences;
        if (prefs == null) return false;
        WazePromptCatalog.Prompt prompt = catalog.forText(text);
        recordUse(prefs, prompt, null);
        if (!isEnabled()) return false;
        if (prompt == null) return ProviderSpeech.speak(text, completion);
        WazePromptAudio clip = WazePromptAudio.saved(app, prefs, prompt);
        if (clip != null) {
            MAIN.post(() -> playChunk(clip, text, completion));
            return true;
        }
        return speakPrompt(prefs, prompt, completion);
    }

    public static boolean speakRecorded(String path, String key, Object completion) {
        SharedPreferences prefs = preferences;
        if (prefs == null) return false;
        WazePromptCatalog.Prompt prompt = catalog.forRecording(path, key);
        recordUse(prefs, prompt, path);
        if (!isEnabled() || prompt == null || WazePromptAudio.saved(app, prefs, prompt) != null) return false;
        return speakPrompt(prefs, prompt, completion);
    }

    private static boolean speakPrompt(SharedPreferences prefs, WazePromptCatalog.Prompt prompt, Object completion) {
        String wording = WazePromptPhrases.pick(WazePromptPhrases.load(prefs, prompt.id));
        return ProviderSpeech.speak(prompt.speechText(wording), completion);
    }

    private static void recordUse(SharedPreferences prefs, WazePromptCatalog.Prompt prompt, String path) {
        if (prompt == null || prompt.bundledAsset != null) return;
        if (path != null && !path.isEmpty()) recentRecordings.put(prompt.id, path);
        String marker = OBSERVED + prompt.id;
        if (!prefs.getBoolean(marker, false)) prefs.edit().putBoolean(marker, true).apply();
    }

    private static boolean showUnbundledPrompt(WazePromptCatalog.Prompt prompt) {
        SharedPreferences prefs = preferences;
        return prefs.getBoolean(OBSERVED + prompt.id, false)
                || prefs.getBoolean(SYSTEM_MODE + prompt.id, false)
                || !customPhrase(prefs, prompt).isEmpty()
                || WazePromptAudio.saved(app, prefs, prompt) != null;
    }

    /** Keep Waze in charge of volume, muting, playback order and completion for file-based sounds. */
    public static String replaceRecording(String path, String key) {
        if (!isEnabled() || path == null) return path;
        WazePromptAudio clip = WazePromptAudio.saved(app, preferences, catalog.forRecording(path, key));
        return clip == null ? path : clip.file.getAbsolutePath();
    }

    public static void stop() {
        ProviderSpeech.stop();
        MAIN.post(() -> {
            for (MediaPlayer player : chunkAudio) player.release();
            chunkAudio.clear();
        });
    }

    private static void playChunk(WazePromptAudio clip, String text, Object completion) {
        MediaPlayer player;
        try {
            player = clip.newPlayer();
        } catch (IOException | RuntimeException error) {
            fallback(text, completion);
            return;
        }
        chunkAudio.add(player);
        Runnable failed = () -> {
            if (release(player)) fallback(text, completion);
        };
        try {
            WazePromptAudio.prepare(player, () -> {
                if (release(player)) ProviderSpeech.completePrompt(completion);
            }, failed);
        } catch (RuntimeException error) {
            failed.run();
        }
    }

    private static boolean release(MediaPlayer player) {
        if (!chunkAudio.remove(player)) return false;
        player.release();
        return true;
    }

    private static void fallback(String text, Object completion) {
        if (!ProviderSpeech.speak(text, completion)) ProviderSpeech.completePrompt(completion);
    }

    static String customPhrase(SharedPreferences prefs, WazePromptCatalog.Prompt prompt) {
        return prefs.getString(prompt.id, "");
    }

    static void setSystemTts(SharedPreferences.Editor edit, WazePromptCatalog.Prompt prompt, boolean enabled) {
        if (enabled) edit.putBoolean(SYSTEM_MODE + prompt.id, true);
        else edit.remove(SYSTEM_MODE + prompt.id);
    }

    /** Called by the native Voice & sound row to mount its trailing control. */
    public static View createVoiceSwitch(View row) {
        Switch toggle = new Switch(row.getContext());
        toggle.setContentDescription("System text-to-speech");
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        layout.setMarginEnd((int) (16 * row.getResources().getDisplayMetrics().density));
        toggle.setLayoutParams(layout);
        bindVoiceSwitch(toggle);
        row.setOnClickListener(view -> toggle.toggle());
        return toggle;
    }

    static void bindVoiceSwitch(Switch toggle) {
        toggle.setThumbTintList(WazePromptEditor.controlTint(toggle.getContext()));
        toggle.setTrackTintList(WazePromptEditor.trackTint(toggle.getContext()));
        toggle.setChecked(isEnabled());
        toggle.setOnCheckedChangeListener((button, enabled) -> {
            SharedPreferences prefs = preferences;
            if (prefs != null) prefs.edit().putBoolean(ENABLED, enabled).apply();
        });
    }

    /** The patch binds these calls to the supported Waze build. */
    static boolean usesImperialUnits() {
        return false;
    }

    static boolean postToNativeThread(Runnable action) {
        return false;
    }

    static String nativePromptPath(String key) {
        return null;
    }

    static void nativePlayTts(String text) {
    }

    static void originalPromptPath(WazePromptCatalog.Prompt prompt, Consumer<String> result) {
        // A downloaded voice pack may say something different from the English MP3 label.
        if (prompt.bundledAsset != null && prompt.bundledAsset.startsWith("res/sound/eng/")) {
            result.accept(null);
            return;
        }
        String key = prompt.nativeKey();
        if (key == null) {
            result.accept(recentRecordings.get(prompt.id));
            return;
        }
        try {
            if (postToNativeThread(() -> {
                String path = null;
                try {
                    path = nativePromptPath(key);
                } catch (RuntimeException | LinkageError ignored) {
                    // Waze might not have a local recording for the selected voice.
                }
                String resolved = path;
                MAIN.post(() -> result.accept(resolved));
            })) return;
        } catch (RuntimeException | LinkageError ignored) {
            // The native engine may be unavailable while starting up.
        }
        result.accept(null);
    }

    /** Ask Waze to synthesize on its own thread. The native player doesn't report playback status. */
    static void previewNativeSpeech(String text, BooleanSupplier isCurrent, Runnable unavailable) {
        try {
            if (postToNativeThread(() -> {
                if (!isCurrent.getAsBoolean()) return;
                try {
                    nativePlayTts(text);
                } catch (RuntimeException | LinkageError error) {
                    MAIN.post(unavailable);
                }
            })) return;
        } catch (RuntimeException | LinkageError ignored) {
            // The native thread may be unavailable while Waze is starting or shutting down.
        }
        unavailable.run();
    }

    public static void bindSettingsRow(View row) {
        row.setOnClickListener(view -> {
            Context context = view.getContext();
            while (context instanceof ContextWrapper) {
                if (context instanceof Activity) {
                    Activity activity = (Activity) context;
                    if (preferences != null && !activity.isFinishing() && !activity.isDestroyed()) showEditor(activity);
                    return;
                }
                Context base = ((ContextWrapper) context).getBaseContext();
                if (base == context) return;
                context = base;
            }
        });
    }

    private static void showEditor(Activity activity) {
        boolean night = (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int theme = night ? android.R.style.Theme_DeviceDefault_Dialog_Alert
                : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity, theme);
        Context context = builder.getContext();
        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        TextView note = new TextView(context);
        String availability = "Shows bundled sounds, prompts Waze has used, and your saved replacements.";
        note.setText(isEnabled() ? availability
                : availability + "\nSystem text-to-speech is off. Waze is using its own voice.");
        int padding = (int) (16 * context.getResources().getDisplayMetrics().density);
        note.setPadding(padding, padding, padding, 0);
        content.addView(note);
        EditText search = new EditText(context);
        search.setHint("Search announcements and sounds");
        search.setSingleLine(true);
        search.setBackgroundTintList(WazePromptEditor.controlTint(context));
        content.addView(search);

        WazePromptCatalog.Units units = usesImperialUnits() ? WazePromptCatalog.Units.IMPERIAL
                : WazePromptCatalog.Units.METRIC;
        List<WazePromptCatalog.Prompt> prompts = new ArrayList<>(catalog.prompts(units, WazeVoicePrompts::showUnbundledPrompt));
        prompts.sort(Comparator.comparing(prompt -> prompt.label, String.CASE_INSENSITIVE_ORDER));
        ListView list = new ListView(context);
        SharedPreferences prefs = preferences;
        ArrayAdapter<WazePromptCatalog.Prompt> adapter = new ArrayAdapter<>(
                context, android.R.layout.simple_list_item_1, new ArrayList<>(prompts)) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                PromptListRow row = convertView instanceof PromptListRow
                        ? (PromptListRow) convertView : new PromptListRow(context);
                WazePromptCatalog.Prompt prompt = getItem(position);
                row.label.setText(prompt.label);
                row.mode.setText(WazePromptEditor.savedModeLabel(context, prefs, prompt));
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) ->
                new WazePromptEditor(activity, theme, prefs, adapter.getItem(position))
                        .show(adapter::notifyDataSetChanged));
        content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                String query = text.toString().trim().toLowerCase(Locale.ROOT).replace('\u2019', '\'');
                adapter.setNotifyOnChange(false);
                adapter.clear();
                for (WazePromptCatalog.Prompt prompt : prompts) {
                    if (prompt.label.toLowerCase(Locale.ROOT).contains(query)
                            || prompt.systemText.toLowerCase(Locale.ROOT).contains(query)
                            || prompt.id.contains(query)) adapter.add(prompt);
                }
                adapter.notifyDataSetChanged();
            }
        });
        AlertDialog dialog = builder
                .setTitle("Edit announcements and sounds")
                .setView(content)
                .setNegativeButton("Close", null)
                .create();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.show();
        WazePromptEditor.tintActions(dialog);
    }

    private static final class PromptListRow extends LinearLayout {
        final TextView label;
        final TextView mode;

        PromptListRow(Context context) {
            super(context);
            float density = getResources().getDisplayMetrics().density;
            int horizontal = (int) (16 * density);
            int vertical = (int) (8 * density);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight((int) (48 * density));
            setPaddingRelative(horizontal, vertical, horizontal, vertical);

            label = new TextView(context);
            label.setTextAppearance(android.R.style.TextAppearance_Material_Subhead);
            addView(label, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));

            mode = new TextView(context);
            mode.setTextAppearance(android.R.style.TextAppearance_Material_Small);
            mode.setPaddingRelative((int) (12 * density), 0, 0, 0);
            addView(mode, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        }
    }
}
