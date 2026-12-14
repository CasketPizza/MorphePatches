package org.ungoogled.waze;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Imports chosen audio into Waze's private storage so it stays available offline. */
final class WazePromptAudio {
    private static final String FILE_KEY = "audio-file:";
    private static final String NAME_KEY = "audio-name:";
    private static final AudioAttributes ATTRIBUTES = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build();

    final File file;
    final String name;

    private WazePromptAudio(File file, String name) {
        this.file = file;
        this.name = name;
    }

    static WazePromptAudio saved(Context context, SharedPreferences preferences, WazePromptCatalog.Prompt prompt) {
        if (prompt == null) return null;
        String id = preferences.getString(FILE_KEY + prompt.id, "");
        if (id.isEmpty() || !id.matches("[a-f0-9-]{36}\\.[a-z0-9]{1,10}")) return null;
        File file = new File(directory(context), id);
        return file.isFile() ? new WazePromptAudio(file, preferences.getString(NAME_KEY + prompt.id, id)) : null;
    }

    static WazePromptAudio importFile(Context context, Uri uri) throws IOException {
        File directory = directory(context);
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not make the announcement audio directory");
        }
        String name = "Selected audio";
        try (Cursor row = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) name = row.getString(0);
        }
        String id = UUID.randomUUID().toString();
        File temporary = new File(directory, id + ".part");
        try {
            try (InputStream in = context.getContentResolver().openInputStream(uri);
                 FileOutputStream out = new FileOutputStream(temporary)) {
                if (in == null) throw new IOException("Could not open the selected audio");
                copy(in, out);
            }
            File file = new File(directory, id + "." + validate(temporary));
            if (!temporary.renameTo(file)) throw new IOException("Could not save the selected audio");
            return new WazePromptAudio(file, name);
        } finally {
            temporary.delete();
        }
    }

    private static String validate(File file) throws IOException {
        byte[] header = new byte[12];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readFully(header);
        }
        boolean wave = header[0] == 'R' && header[1] == 'I'
                && header[2] == 'F' && header[3] == 'F' && header[8] == 'W'
                && header[9] == 'A' && header[10] == 'V' && header[11] == 'E';
        boolean mp3 = (header[0] == 'I' && header[1] == 'D' && header[2] == '3')
                || ((header[0] & 0xff) == 0xff && (header[1] & 0xe0) == 0xe0);
        if (!wave && !mp3) throw new IOException("The selected file is not MP3 or WAV");
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat track = extractor.getTrackFormat(i);
                String mime = track.getString(MediaFormat.KEY_MIME);
                if (wave && mime != null && mime.startsWith("audio/")) return "wav";
                if (mp3 && "audio/mpeg".equals(mime)) return "mp3";
            }
            throw new IOException("The selected file has no audio track");
        } finally {
            extractor.release();
        }
    }

    void save(SharedPreferences.Editor editor, String promptId) {
        editor.putString(FILE_KEY + promptId, file.getName());
        editor.putString(NAME_KEY + promptId, name);
    }

    static void clear(SharedPreferences.Editor editor, String promptId) {
        editor.remove(FILE_KEY + promptId).remove(NAME_KEY + promptId);
    }

    /** Old files are kept until restart, so an already queued playback can still open its file. */
    static void prune(Context context, SharedPreferences preferences) {
        Set<Object> referenced = new HashSet<>();
        preferences.getAll().forEach((key, value) -> {
            if (key.startsWith(FILE_KEY)) referenced.add(value);
        });
        File[] files = directory(context).listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        for (File file : files) {
            if (file.lastModified() < cutoff && !referenced.contains(file.getName())) file.delete();
        }
    }

    MediaPlayer newPlayer() throws IOException {
        return filePlayer(file.getAbsolutePath());
    }

    private static MediaPlayer filePlayer(String path) throws IOException {
        MediaPlayer player = new MediaPlayer();
        try {
            player.setAudioAttributes(ATTRIBUTES);
            player.setDataSource(path);
            return player;
        } catch (IOException | RuntimeException error) {
            player.release();
            throw error;
        }
    }

    static MediaPlayer defaultPlayer(Context context, String nativePath, String bundledAsset) throws IOException {
        if (nativePath != null && !nativePath.isEmpty()) {
            String path = nativePath.startsWith("file:") ? Uri.parse(nativePath).getPath() : nativePath;
            if (path != null) {
                try {
                    if (new File(path).isFile()) return filePlayer(path);
                    String asset = path.startsWith("/android_asset/") ? path.substring("/android_asset/".length()) : path;
                    if (asset.startsWith("res/sound/")) return bundledPlayer(context, asset);
                } catch (IOException | RuntimeException ignored) {
                    // Fall back to the real recording bundled with Waze if the selected pack is unavailable.
                }
            }
        }
        return bundledAsset == null ? null : bundledPlayer(context, bundledAsset);
    }

    static MediaPlayer bundledPlayer(Context context, String asset) throws IOException {
        // Waze's packaged MP3 files can be ZIP-compressed, so AssetManager.openFd is not sufficient.
        File temporary = File.createTempFile("waze-sound-preview-", ".mp3", context.getCacheDir());
        MediaPlayer player = new MediaPlayer();
        try {
            try (InputStream input = context.getAssets().open(asset);
                 FileOutputStream out = new FileOutputStream(temporary)) {
                copy(input, out);
            }
            player.setAudioAttributes(ATTRIBUTES);
            try (FileInputStream input = new FileInputStream(temporary)) {
                player.setDataSource(input.getFD());
            }
            return player;
        } catch (IOException | RuntimeException error) {
            player.release();
            throw error;
        } finally {
            temporary.delete();
        }
    }

    private static void copy(InputStream in, FileOutputStream out) throws IOException {
        byte[] buffer = new byte[16384];
        int count;
        while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
    }

    static void prepare(MediaPlayer player, Runnable finished, Runnable failed) {
        player.setOnCompletionListener(ignored -> finished.run());
        player.setOnErrorListener((ignored, what, extra) -> {
            failed.run();
            return true;
        });
        player.setOnPreparedListener(ready -> {
            try {
                ready.start();
            } catch (RuntimeException error) {
                failed.run();
            }
        });
        player.prepareAsync();
    }

    private static File directory(Context context) {
        return new File(context.getFilesDir(), "waze-announcement-audio");
    }
}
