package org.aidroid.shell;

import android.Manifest;
import android.app.AlertDialog;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.wifi.WifiManager;
import android.os.AsyncTask;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

public final class AidroidShell extends Activity {
    private static final int REQUEST_STORAGE = 42;
    private static final String CATALOG_PATH = "/system/etc/aidroid/models.json";
    private static final String SERVER_URL = "http://127.0.0.1:8080";
    private final StringBuilder tasks = new StringBuilder();
    private TextView diagnostics;
    private TextView taskView;
    private TextView aiStatus;
    private ImageView aiIcon;
    private TextView chatHistory;
    private EditText chatInput;
    private JSONObject selectedModel;
    private File selectedModelFile;
    private Process serverProcess;

    private interface ClickAction {
        void run();
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        buildUi();
        refreshStatus();
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView text(String value, int sizeSp) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(0xffe6edf3);
        view.setTextSize(sizeSp);
        view.setPadding(dp(8), dp(6), dp(8), dp(6));
        return view;
    }

    private Button button(String label, final ClickAction action) {
        Button button = new Button(this);
        button.setText(label);
        button.setMinHeight(dp(56));
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                action.run();
            }
        });
        return button;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(0xff101820);

        LinearLayout desktop = new LinearLayout(this);
        desktop.setOrientation(LinearLayout.VERTICAL);
        desktop.setPadding(dp(12), dp(18), dp(8), dp(8));
        root.addView(desktop, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 3f));

        TextView title = text("Aidroid 1.0  |  Live PC", 24);
        desktop.addView(title);
        TextView welcome = text("Welcome. This live session does not install to your disk.", 14);
        desktop.addView(welcome);

        diagnostics = text("", 14);
        ScrollView statusScroll = new ScrollView(this);
        statusScroll.addView(diagnostics);
        desktop.addView(statusScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout taskbar = new LinearLayout(this);
        taskbar.setOrientation(LinearLayout.HORIZONTAL);
        taskbar.addView(button("Refresh", new ClickAction() {
            @Override
            public void run() {
                refreshStatus();
            }
        }));
        taskbar.addView(button("Wi-Fi settings", new ClickAction() {
            @Override
            public void run() {
                openWifiSettings();
            }
        }));
        desktop.addView(taskbar);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(18), dp(12), dp(8));
        panel.setBackgroundColor(0xff17232d);
        root.addView(panel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        aiIcon = new ImageView(this);
        statusRow.addView(aiIcon, new LinearLayout.LayoutParams(dp(32), dp(32)));
        aiStatus = text("Local AI: checking", 16);
        statusRow.addView(aiStatus, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(statusRow);
        panel.addView(button("Choose / download model", new ClickAction() {
            @Override
            public void run() {
                chooseModel();
            }
        }));
        panel.addView(button("Start local AI", new ClickAction() {
            @Override
            public void run() {
                startServer();
            }
        }));
        panel.addView(button("Read hardware manifest", new ClickAction() {
            @Override
            public void run() {
                requestBroker("read_manifest");
            }
        }));
        panel.addView(button("Refresh Wi-Fi status", new ClickAction() {
            @Override
            public void run() {
                requestBroker("refresh_wifi");
            }
        }));
        panel.addView(button("Apply ZRAM", new ClickAction() {
            @Override
            public void run() {
                confirmZram();
            }
        }));
        taskView = text("", 12);
        panel.addView(taskView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(80)));

        chatHistory = text("Local chat is served at " + SERVER_URL, 12);
        ScrollView chatScroll = new ScrollView(this);
        chatScroll.addView(chatHistory);
        panel.addView(chatScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        chatInput = new EditText(this);
        chatInput.setSingleLine(true);
        chatInput.setHint("Ask the local model");
        panel.addView(chatInput);
        panel.addView(button("Send", new ClickAction() {
            @Override
            public void run() {
                sendChat();
            }
        }));

        root.setFocusableInTouchMode(true);
        setContentView(root);
        root.requestFocus();
    }

    private void refreshStatus() {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ((ActivityManager) getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(memory);
        long totalMb = memory.totalMem / (1024 * 1024);
        String wifi = "unavailable";
        try {
            WifiManager manager = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            wifi = manager != null && manager.isWifiEnabled() ? "enabled" : "disabled";
        } catch (SecurityException ignored) {
            wifi = "permission required";
        }

        File manifest = findManifest();
        String zram = readTextFile("/proc/swaps");
        String model = modelForRam(totalMb);
        StringBuilder status = new StringBuilder();
        status.append("RAM: ").append(totalMb).append(" MB\n");
        status.append("Wi-Fi radio: ").append(wifi).append('\n');
        status.append("Swap: ").append(zram.isEmpty() ? "not active" : zram.trim()).append('\n');
        status.append("Recommended model: ").append(model).append('\n');
        status.append("Hardware manifest: ")
                .append(manifest == null ? "Ventoy Aidroid_Data not mounted" : manifest.getAbsolutePath())
                .append('\n');
        status.append("Input: volume keys move focus; Enter selects. Wi-Fi association requires your choice.\n\n");
        if (manifest != null) {
            status.append(readTextFile(manifest.getAbsolutePath()));
        }
        diagnostics.setText(status.toString());
        boolean serverRunning = serverProcess != null && serverProcess.isAlive();
        aiStatus.setText("Local AI: " + (serverRunning ? "running" : "stopped"));
        if (serverRunning) {
            aiIcon.setImageResource(R.drawable.ic_ai_ready_24x24);
        } else if (selectedModel != null
                && selectedModel.optString("id").startsWith("smollm2")) {
            aiIcon.setImageResource(R.drawable.ic_ai_nano_24x24);
        } else {
            aiIcon.setImageResource(R.drawable.ic_ai_error_24x24);
        }
        appendTask("Status refreshed");
    }

    private String modelForRam(long ramMb) {
        try {
            JSONArray models = new JSONObject(readTextFile(CATALOG_PATH)).getJSONArray("models");
            JSONObject chosen = null;
            int minimum = -1;
            for (int i = 0; i < models.length(); i++) {
                JSONObject model = models.getJSONObject(i);
                int required = model.getInt("minimum_ram_mb");
                if (required <= ramMb && required > minimum) {
                    chosen = model;
                    minimum = required;
                }
            }
            selectedModel = chosen;
            return chosen == null ? "none (RAM below minimum)" : chosen.getString("name");
        } catch (Exception error) {
            selectedModel = null;
            return "catalog unavailable: " + error.getMessage();
        }
    }

    private File findAidroidData() {
        File storage = new File("/storage");
        File[] volumes = storage.listFiles();
        if (volumes == null) {
            return null;
        }
        for (File volume : volumes) {
            if (!volume.isDirectory() || "emulated".equals(volume.getName())
                    || "self".equals(volume.getName())) {
                continue;
            }
            File data = new File(volume, "Aidroid_Data");
            if (data.isDirectory() && data.canWrite()) {
                return data;
            }
        }
        return null;
    }

    private File findManifest() {
        File data = findAidroidData();
        return data == null ? null : new File(data, "hw_manifest.log");
    }

    private void chooseModel() {
        if (selectedModel == null) {
            refreshStatus();
        }
        if (selectedModel == null) {
            toast("No compatible model is available for this RAM size.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE}, REQUEST_STORAGE);
            return;
        }
        File data = findAidroidData();
        if (data == null) {
            toast("Mount Ventoy with an Aidroid_Data folder first.");
            return;
        }
        new ModelDownloadTask().execute(selectedModel, data);
    }

    private final class ModelDownloadTask extends AsyncTask<Object, String, File> {
        private Exception failure;

        @Override
        protected File doInBackground(Object... args) {
            JSONObject model = (JSONObject) args[0];
            File data = (File) args[1];
            File models = new File(data, "models");
            if (!models.exists() && !models.mkdirs()) {
                failure = new IllegalStateException("Cannot create " + models);
                return null;
            }
            File destination = new File(models, model.optString("filename",
                    model.optString("id") + ".gguf"));
            File partial = new File(models, destination.getName() + ".part");
            HttpURLConnection connection = null;
            try {
                long expectedSize = model.getLong("size_bytes");
                String expectedHash = model.getString("sha256");
                if (destination.isFile() && destination.length() == expectedSize
                        && expectedHash.equals(sha256(destination))) {
                    return destination;
                }
                connection = (HttpURLConnection) new URL(model.getString("url")).openConnection();
                connection.setConnectTimeout(20000);
                connection.setReadTimeout(60000);
                connection.setInstanceFollowRedirects(true);
                connection.connect();
                if (connection.getResponseCode() < 200 || connection.getResponseCode() >= 300) {
                    throw new IllegalStateException("HTTP " + connection.getResponseCode());
                }
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long received = 0;
                byte[] buffer = new byte[65536];
                try (InputStream input = new BufferedInputStream(connection.getInputStream());
                     OutputStream output = new BufferedOutputStream(new FileOutputStream(partial))) {
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        received += count;
                        if (received > expectedSize) {
                            throw new IllegalStateException("Model exceeds catalog size.");
                        }
                        digest.update(buffer, 0, count);
                        output.write(buffer, 0, count);
                        if (expectedSize > 0) {
                            publishProgress(String.format(Locale.US, "Downloading %.1f%%",
                                    100.0 * received / expectedSize));
                        }
                    }
                }
                if (received != expectedSize) {
                    throw new IllegalStateException("Downloaded size does not match catalog.");
                }
                if (!expectedHash.equals(toHex(digest.digest()))) {
                    throw new IllegalStateException("SHA-256 verification failed.");
                }
                if (destination.exists() && !destination.delete()) {
                    throw new IllegalStateException("Cannot replace old model.");
                }
                if (!partial.renameTo(destination)) {
                    throw new IllegalStateException("Cannot finalize downloaded model.");
                }
                return destination;
            } catch (Exception error) {
                failure = error;
                partial.delete();
                return null;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }

        @Override
        protected void onProgressUpdate(String... values) {
            appendTask(values[0]);
        }

        @Override
        protected void onPostExecute(File file) {
            if (file == null) {
                appendTask("Download failed: " + (failure == null ? "unknown error" : failure));
                toast("Model download or checksum verification failed.");
                return;
            }
            selectedModelFile = file;
            appendTask("Verified model saved: " + file.getAbsolutePath());
            toast("Model downloaded and verified.");
        }
    }

    private String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        return toHex(digest.digest());
    }

    private String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.US, "%02x", value & 0xff));
        }
        return result.toString();
    }

    private void startServer() {
        if (serverProcess != null) {
            appendTask("Local runtime already started");
            return;
        }
        if (selectedModelFile == null || !selectedModelFile.isFile()) {
            toast("Download and verify a model first.");
            return;
        }
        File runtime = new File("/system/bin/llama-server");
        if (!runtime.canExecute()) {
            toast("Android-compatible llama-server is missing.");
            appendTask("Runtime is not executable or SELinux denied it");
            return;
        }
        try {
            serverProcess = new ProcessBuilder(runtime.getAbsolutePath(), "--model",
                    selectedModelFile.getAbsolutePath(), "--host", "127.0.0.1",
                    "--port", "8080", "--ctx-size", "1024", "--threads", "2")
                    .redirectErrorStream(true).start();
            aiStatus.setText("● Local AI: starting");
            appendTask("Started llama-server on 127.0.0.1:8080");
            final Process process = serverProcess;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try (InputStream input = process.getInputStream()) {
                        byte[] buffer = new byte[2048];
                        while (input.read(buffer) != -1) {
                        }
                        final int exitCode = process.waitFor();
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (serverProcess == process) {
                                    serverProcess = null;
                                }
                                appendTask("Runtime exited with status " + exitCode);
                                refreshStatus();
                            }
                        });
                    } catch (final Exception error) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                appendTask("Runtime log reader stopped: " + error.getMessage());
                            }
                        });
                    }
                }
            }, "aidroid-server-log").start();
        } catch (Exception error) {
            appendTask("Runtime start failed: " + error.getMessage());
            toast("Could not start the local runtime.");
        }
    }

    private void sendChat() {
        String prompt = chatInput.getText().toString().trim();
        if (prompt.isEmpty()) {
            return;
        }
        chatInput.setText("");
        chatHistory.append("\n\nYou: " + prompt + "\nAidroid: …");
        new AsyncTask<String, Void, String>() {
            private Exception failure;

            @Override
            protected String doInBackground(String... values) {
                HttpURLConnection connection = null;
                try {
                    connection = (HttpURLConnection) new URL(SERVER_URL + "/completion")
                            .openConnection();
                    connection.setConnectTimeout(5000);
                    connection.setReadTimeout(120000);
                    connection.setRequestMethod("POST");
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    JSONObject request = new JSONObject();
                    request.put("prompt", values[0]);
                    request.put("n_predict", 128);
                    byte[] payload = request.toString().getBytes("UTF-8");
                    try (OutputStream output = connection.getOutputStream()) {
                        output.write(payload);
                    }
                    if (connection.getResponseCode() != 200) {
                        throw new IllegalStateException("HTTP " + connection.getResponseCode());
                    }
                    ByteArrayOutputStream response = new ByteArrayOutputStream();
                    try (InputStream input = connection.getInputStream()) {
                        byte[] buffer = new byte[2048];
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            response.write(buffer, 0, count);
                        }
                    }
                    return new JSONObject(new String(response.toByteArray(), "UTF-8"))
                            .optString("content", "No response content");
                } catch (Exception error) {
                    failure = error;
                    return null;
                } finally {
                    if (connection != null) {
                        connection.disconnect();
                    }
                }
            }

            @Override
            protected void onPostExecute(String result) {
                if (result == null) {
                    chatHistory.append("\nChat unavailable: "
                            + (failure == null ? "unknown error" : failure.getMessage()));
                } else {
                    chatHistory.append("\n" + result);
                }
            }
        }.execute(prompt);
    }

    private void openWifiSettings() {
        startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
    }

    private void confirmZram() {
        new AlertDialog.Builder(this)
                .setTitle("Apply ZRAM")
                .setMessage("Configure and activate the fixed 150% ZRAM policy for systems below 4 GB RAM?")
                .setPositiveButton("Apply", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        requestBroker("apply_zram");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void requestBroker(final String action) {
        new AsyncTask<String, Void, String>() {
            private Exception failure;

            @Override
            protected String doInBackground(String... actions) {
                try (LocalSocket socket = new LocalSocket()) {
                    socket.connect(new LocalSocketAddress("/dev/socket/aidroid-broker",
                            LocalSocketAddress.Namespace.FILESYSTEM));
                    try (OutputStream output = socket.getOutputStream();
                         InputStream input = socket.getInputStream()) {
                        output.write((actions[0] + "\n").getBytes("US-ASCII"));
                        output.flush();
                        ByteArrayOutputStream response = new ByteArrayOutputStream();
                        byte[] buffer = new byte[1024];
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            if (response.size() + count > 16384) {
                                throw new IllegalStateException("Broker response exceeded limit.");
                            }
                            response.write(buffer, 0, count);
                        }
                        return new String(response.toByteArray(), "UTF-8");
                    }
                } catch (Exception error) {
                    failure = error;
                    return null;
                }
            }

            @Override
            protected void onPostExecute(String result) {
                if (result == null) {
                    String message = "Broker " + action + " failed: "
                            + (failure == null ? "unknown error" : failure.getMessage());
                    appendTask(message);
                    toast(message);
                    return;
                }
                if ("read_manifest".equals(action)) {
                    diagnostics.setText(result);
                }
                appendTask(action + ": " + result.trim());
                if ("apply_zram".equals(action)) {
                    refreshStatus();
                }
            }
        }.execute(action);
    }

    private String readTextFile(String path) {
        try {
            File file = new File(path);
            if (!file.isFile()) {
                return "";
            }
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            try (InputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    result.write(buffer, 0, count);
                }
            }
            return new String(result.toByteArray(), "UTF-8");
        } catch (Exception error) {
            return "";
        }
    }

    private void appendTask(String line) {
        tasks.append("- ").append(line).append('\n');
        if (tasks.length() > 3000) {
            tasks.delete(0, tasks.length() - 3000);
        }
        if (taskView != null) {
            taskView.setText(tasks.toString());
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQUEST_STORAGE && results.length > 0
                && results[0] == PackageManager.PERMISSION_GRANTED) {
            chooseModel();
        } else if (requestCode == REQUEST_STORAGE) {
            toast("Storage access is needed to save a model to Ventoy.");
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            View focus = getCurrentFocus();
            if (focus != null) {
                View next = focus.focusSearch(View.FOCUS_UP);
                if (next != null) {
                    next.requestFocus();
                }
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            View focus = getCurrentFocus();
            if (focus != null) {
                View next = focus.focusSearch(View.FOCUS_DOWN);
                if (next != null) {
                    next.requestFocus();
                }
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_POWER) {
            View focus = getCurrentFocus();
            if (focus != null) {
                focus.performClick();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }
}
