package org.ungoogled.waze;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Fragment;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** One announcement's edit dialog, with unsaved choices isolated until Save. */
public final class WazePromptEditor {
    private static final int PRESET = 1;
    private static final int TEXT = 2;
    private static final int AUDIO = 3;

    private final Activity activity;
    private final AlertDialog.Builder builder;
    private final SharedPreferences preferences;
    private final WazePromptCatalog.Prompt prompt;
    private final WazePromptAudio savedAudio;
    private AlertDialog dialog;
    private EditText input;
    private RadioGroup modes;
    private TextView presetText;
    private Button chooseFile;
    private TextView fileName;
    private WazePromptAudio pendingAudio;
    private MediaPlayer preview;
    private TextToSpeech speechPreview;
    private boolean speechPreviewReady;
    private String pendingSpeech;
    private volatile int previewGeneration;
    private boolean importing;

    WazePromptEditor(Activity activity, int theme, SharedPreferences preferences, WazePromptCatalog.Prompt prompt) {
        this.activity = activity;
        this.builder = new AlertDialog.Builder(activity, theme);
        this.preferences = preferences;
        this.prompt = prompt;
        savedAudio = WazePromptAudio.saved(activity, preferences, prompt);
    }

    static String savedModeLabel(Context context, SharedPreferences prefs, WazePromptCatalog.Prompt prompt) {
        int mode = savedMode(WazePromptAudio.saved(context, prefs, prompt), WazeVoicePrompts.customPhrase(prefs, prompt));
        if (mode == AUDIO) return "(file)";
        if (mode == TEXT) return "(custom)";
        return "(preset)";
    }

    private static int savedMode(WazePromptAudio audio, String text) {
        if (audio != null) return AUDIO;
        return text.isEmpty() ? PRESET : TEXT;
    }

    void show(Runnable onSaved) {
        Context theme = builder.getContext();
        LinearLayout content = new LinearLayout(theme);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * theme.getResources().getDisplayMetrics().density);
        content.setPadding(padding, 0, padding, 0);

        Button original = new Button(theme);
        original.setText("Play Waze original");
        original.setAllCaps(false);
        original.setBackgroundTintList(trackTint(theme));
        original.setTextColor(controlTint(theme));
        original.setOnClickListener(view -> playOriginal());
        content.addView(original);

        TextView heading = new TextView(theme);
        heading.setText("Replacement");
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(0, padding, 0, padding / 4);
        content.addView(heading);

        modes = new RadioGroup(theme);
        addMode(theme, PRESET, "TTS preset phrase");
        addMode(theme, TEXT, "TTS custom phrase");
        addMode(theme, AUDIO, "Audio file");
        content.addView(modes);

        presetText = new TextView(theme);
        presetText.setText(prompt.systemText);
        presetText.setPadding(padding / 2, padding / 4, padding / 2, padding / 2);
        content.addView(presetText);

        input = new EditText(theme);
        input.setHint("Replacement wording");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(TextToSpeech.getMaxSpeechInputLength())});
        String savedText = WazeVoicePrompts.customPhrase(preferences, prompt);
        input.setText(savedText);
        input.setMaxLines(4);
        input.setBackgroundTintList(controlTint(theme));
        content.addView(input);

        fileName = new TextView(theme);
        content.addView(fileName);
        chooseFile = new Button(theme);
        chooseFile.setText("Choose MP3 or WAV");
        chooseFile.setAllCaps(false);
        chooseFile.setBackgroundTintList(trackTint(theme));
        chooseFile.setTextColor(controlTint(theme));
        chooseFile.setOnClickListener(view -> pickAudio());
        content.addView(chooseFile);

        ScrollView scroll = new ScrollView(theme);
        scroll.addView(content);
        dialog = builder.setTitle(prompt.label).setView(scroll)
                .setPositiveButton("Save", null)
                .setNeutralButton("Preview", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialog.setOnShowListener(window -> {
            tintActions(dialog);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> save(onSaved));
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> play());
            modes.setOnCheckedChangeListener((group, checked) -> {
                stopPreview();
                refresh();
            });
            modes.check(savedMode(savedAudio, savedText));
            refresh();
        });
        dialog.setOnDismissListener(window -> {
            stopPreview();
            if (speechPreview != null) speechPreview.shutdown();
            discardPending();
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        dialog.show();
    }

    private void addMode(Context context, int id, String label) {
        RadioButton button = new RadioButton(context);
        button.setId(id);
        button.setText(label);
        button.setMinHeight((int) (44 * context.getResources().getDisplayMetrics().density));
        button.setButtonTintList(controlTint(context));
        modes.addView(button);
    }

    private void refresh() {
        int mode = modes.getCheckedRadioButtonId();
        presetText.setVisibility(mode == PRESET ? View.VISIBLE : View.GONE);
        input.setVisibility(mode == TEXT ? View.VISIBLE : View.GONE);
        chooseFile.setVisibility(mode == AUDIO ? View.VISIBLE : View.GONE);
        fileName.setVisibility(mode == AUDIO ? View.VISIBLE : View.GONE);
        chooseFile.setEnabled(!importing);
        boolean hasChoice = mode != View.NO_ID && !importing;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(hasChoice);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(hasChoice);
        WazePromptAudio clip = audio();
        fileName.setText(importing ? "Importing audio…" : clip == null ? "No audio file chosen" : clip.name);
    }

    private WazePromptAudio audio() {
        return pendingAudio != null ? pendingAudio : savedAudio;
    }

    private void pickAudio() {
        stopPreview();
        FilePicker picker = new FilePicker();
        picker.onResult = this::importAudio;
        try {
            activity.getFragmentManager().beginTransaction().add(picker, "waze-prompt-audio-picker").commitNow();
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("audio/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES,
                            new String[]{"audio/mpeg", "audio/mp3", "audio/wav", "audio/x-wav", "audio/wave"})
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            picker.startActivityForResult(intent, 1);
        } catch (RuntimeException error) {
            picker.remove();
            tell("Could not open the Android audio picker");
        }
    }

    private void importAudio(Uri uri) {
        if (uri == null || !dialog.isShowing()) return;
        importing = true;
        refresh();
        Context app = activity.getApplicationContext();
        CompletableFuture.supplyAsync(() -> {
            try {
                return WazePromptAudio.importFile(app, uri);
            } catch (IOException | RuntimeException error) {
                Log.w("WazeVoicePrompts", "Could not import announcement audio");
                return null;
            }
        }).thenAccept(clip -> activity.runOnUiThread(() -> {
            importing = false;
            if (!dialog.isShowing()) {
                if (clip != null) clip.file.delete();
                return;
            }
            if (clip != null) {
                discardPending();
                pendingAudio = clip;
            } else {
                tell("Could not import this file. Choose a playable MP3 or WAV.");
            }
            refresh();
        }));
    }

    private void save(Runnable onSaved) {
        int mode = modes.getCheckedRadioButtonId();
        String text = input.getText().toString().trim();
        WazePromptAudio clip = audio();
        if (mode == TEXT && text.isEmpty()) {
            input.setError("Enter a phrase, or choose TTS preset phrase");
            return;
        }
        if (mode == AUDIO && clip == null) {
            tell("Choose an audio file first");
            return;
        }
        SharedPreferences.Editor edit = preferences.edit();
        WazeVoicePrompts.setSystemTts(edit, prompt, mode == PRESET);
        if (mode == TEXT) edit.putString(prompt.id, text);
        else edit.remove(prompt.id);
        if (mode == AUDIO) {
            clip.save(edit, prompt.id);
            pendingAudio = null;
        } else {
            WazePromptAudio.clear(edit, prompt.id);
        }
        edit.apply();
        dialog.dismiss();
        onSaved.run();
    }

    private void playOriginal() {
        stopPreview();
        int generation = previewGeneration;
        WazeVoicePrompts.originalPromptPath(prompt, path -> {
            if (!dialog.isShowing() || generation != previewGeneration) return;
            try {
                preview = WazePromptAudio.defaultPlayer(activity, path, prompt.bundledAsset);
                if (preview != null) {
                    startPreview();
                } else {
                    WazeVoicePrompts.previewNativeSpeech(prompt.systemText, () -> generation == previewGeneration, () -> {
                        if (generation == previewGeneration && dialog.isShowing()) {
                            tell("Waze voice preview is unavailable.");
                        }
                    });
                }
            } catch (IOException | RuntimeException error) {
                previewFailed();
            }
        });
    }

    private void play() {
        stopPreview();
        int mode = modes.getCheckedRadioButtonId();
        WazePromptAudio clip = audio();
        try {
            if (mode == AUDIO && clip != null) {
                preview = clip.newPlayer();
                startPreview();
            } else {
                String text = mode == TEXT ? input.getText().toString().trim() : prompt.systemText;
                if (mode == AUDIO) tell("Choose an audio file first");
                else if (mode == TEXT && text.isEmpty()) input.setError("Enter wording to preview");
                else playSpeech(text);
            }
        } catch (IOException | RuntimeException error) {
            previewFailed();
        }
    }

    /** Use an independent queue so comparing previews never stops navigation speech. */
    private void playSpeech(String text) {
        pendingSpeech = text;
        if (speechPreviewReady) {
            speakPendingPreview();
        } else if (speechPreview == null) {
            Handler main = new Handler(Looper.getMainLooper());
            speechPreview = new TextToSpeech(activity.getApplicationContext(), status -> main.post(() -> {
                if (!dialog.isShowing()) return;
                if (status != TextToSpeech.SUCCESS) {
                    speechPreviewFailed();
                    return;
                }
                try {
                    speechPreview.setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                    speechPreviewReady = true;
                    speakPendingPreview();
                } catch (RuntimeException error) {
                    speechPreviewFailed();
                }
            }));
        }
    }

    private void speechPreviewFailed() {
        speechPreviewReady = false;
        speechPreview.shutdown();
        speechPreview = null;
        if (pendingSpeech != null) tell("Android text-to-speech is unavailable");
        pendingSpeech = null;
    }

    private void speakPendingPreview() {
        String text = pendingSpeech;
        pendingSpeech = null;
        if (text != null && speechPreview.speak(text, TextToSpeech.QUEUE_FLUSH, null, "waze-editor-preview")
                != TextToSpeech.SUCCESS) {
            tell("Android text-to-speech is unavailable");
        }
    }

    private void startPreview() {
        MediaPlayer player = preview;
        WazePromptAudio.prepare(player, () -> {
            if (preview == player) stopPreview();
        }, () -> {
            if (preview == player) previewFailed();
        });
    }

    private void previewFailed() {
        stopPreview();
        tell("Could not play this audio");
    }

    private void stopPreview() {
        previewGeneration++;
        pendingSpeech = null;
        if (speechPreviewReady) speechPreview.stop();
        MediaPlayer player = preview;
        preview = null;
        if (player != null) player.release();
    }

    private void discardPending() {
        if (pendingAudio != null) {
            pendingAudio.file.delete();
            pendingAudio = null;
        }
    }

    private void tell(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    static void tintActions(AlertDialog dialog) {
        for (int action : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL}) {
            Button button = dialog.getButton(action);
            if (button == null) continue;
            button.setTextColor(controlTint(button.getContext()));
            button.setBackgroundTintList(trackTint(button.getContext()));
        }
    }

    static ColorStateList controlTint(Context context) {
        return neutralTint(context, 0xffe5e5e5, 0xff424242, 0xff9e9e9e, 0xff696969);
    }

    static ColorStateList trackTint(Context context) {
        return neutralTint(context, 0xff666666, 0xffbdbdbd, 0xff484848, 0xffdddddd);
    }

    private static ColorStateList neutralTint(Context context, int nightActive, int dayActive, int nightIdle, int dayIdle) {
        boolean night = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        return new ColorStateList(
                new int[][]{{-android.R.attr.state_enabled}, {android.R.attr.state_checked}, {android.R.attr.state_focused}, {}},
                new int[]{night ? 0xff777777 : 0xffaaaaaa, night ? nightActive : dayActive,
                        night ? nightActive : dayActive, night ? nightIdle : dayIdle});
    }

    /** The phone's Activity owns the picker result, independently of Waze's settings implementation. */
    public static final class FilePicker extends Fragment {
        private Consumer<Uri> onResult;

        @Override public void onActivityResult(int requestCode, int resultCode, Intent data) {
            super.onActivityResult(requestCode, resultCode, data);
            if (requestCode != 1) return;
            Consumer<Uri> result = onResult;
            onResult = null;
            remove();
            if (result != null && resultCode == Activity.RESULT_OK && data != null) result.accept(data.getData());
        }

        private void remove() {
            if (isAdded()) getFragmentManager().beginTransaction().remove(this).commitAllowingStateLoss();
        }
    }
}
