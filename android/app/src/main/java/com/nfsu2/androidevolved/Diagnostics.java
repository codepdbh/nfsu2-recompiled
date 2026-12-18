package com.nfsu2.androidevolved;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Process;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Crash detection and tester reports (after the MW port). Reports contain this app's own log, the
 * device and the launcher options; never game files or saves. Nothing is uploaded automatically.
 * The issue text carries the error lines of the last session; the full ZIP is only saved when the
 * player asks for it.
 */
final class Diagnostics {
    static final String ISSUES = "https://github.com/codepdbh/nfsu2-recompiled/issues/new";
    private static final int LIMIT = 4 * 1024 * 1024;
    private static final String PREFS = "nfsu2_diagnostics";

    /** A crash of the :game process the player has not been asked about yet, or null. */
    static String unreportedCrash(Context context) {
        if (Build.VERSION.SDK_INT < 30) return null;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, 0);
        long seen = prefs.getLong("crash_seen", 0);
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return null;
        try {
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 8)) {
                if (exit.getTimestamp() <= seen || !exit.getProcessName().endsWith(":game")) continue;
                int reason = exit.getReason();
                if (reason == ApplicationExitInfo.REASON_CRASH || reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                        || reason == ApplicationExitInfo.REASON_ANR) {
                    return (reason == ApplicationExitInfo.REASON_ANR ? "El juego dejó de responder" : "El juego se cerró inesperadamente")
                            + (exit.getDescription() == null ? "" : " (" + exit.getDescription() + ")");
                }
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    static void acknowledgeCrashes(Context context) {
        context.getSharedPreferences(PREFS, 0).edit().putLong("crash_seen", System.currentTimeMillis()).apply();
    }

    static String summary(Context context) {
        GpuDrivers.Driver driver = GpuDrivers.selected(context);
        return "NFSU2 Android Evolved " + ReleaseUpdates.installed(context)
                + "\nAPK ABI: " + (Process.is64Bit() ? "arm64-v8a" : "armeabi-v7a")
                + "\nTeléfono: " + Build.MANUFACTURER + " " + Build.MODEL
                + "\nAndroid: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + "\nSoC: " + (Build.VERSION.SDK_INT >= 31 ? Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL : Build.HARDWARE)
                + "\nDriver Vulkan: " + (driver == null ? "Sistema" : driver.name)
                + "\nMods: " + GameMods.describe(GameOptions.get(context, GameOptions.MODS).equals("on")) + "\n";
    }

    static File createReport(Context context) throws Exception {
        File directory = new File(context.getCacheDir(), "reports");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("No se pudo crear el informe.");
        File[] old = directory.listFiles();
        if (old != null) for (File file : old)
            if (file.isFile() && file.lastModified() < System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)) file.delete();
        String date = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File report = new File(directory, "NFSU2-diagnostico-" + date + ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(report))) {
            StringBuilder info = new StringBuilder(summary(context));
            info.append("Fecha: ").append(new Date()).append("\nABI: ").append(Arrays.toString(Build.SUPPORTED_ABIS))
                    .append("\n\nOpciones:\n");
            for (GameOptions.Option option : GameOptions.ALL)
                info.append(option.key).append('=').append(GameOptions.get(context, option.key)).append('\n');
            info.append("language=").append(GameOptions.language(context)).append('\n');
            add(zip, "informe.txt", info.toString().getBytes(StandardCharsets.UTF_8));
            add(zip, "logcat.txt", logcat(0));
            // The game's own log (game_log.h): kept after Android drops its logcat lines.
            for (String name : new String[] {"game.log", "game-previous.log", "game-older.log"}) {
                File log = new File(context.getFilesDir(), name);
                if (log.isFile()) try (java.io.FileInputStream input = new java.io.FileInputStream(log)) { add(zip, name, readLimited(input)); }
            }
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (Build.VERSION.SDK_INT >= 30 && manager != null) addExitInfo(zip, manager, context);
        } catch (Exception error) {
            report.delete();
            throw error;
        }
        return report;
    }

    /** The session the report is about, oldest line first, in the threadtime layout compact()
     *  reads. It comes from the game's own files/game.log (game_log.h, crash_report.h): by the
     *  time the player reports, Android has usually dropped it from logcat. A player who opened
     *  the game again after a crash gets the session that crashed. */
    static String logTail(Context context) {
        String text = "";
        for (String name : new String[] {"game.log", "game-previous.log", "game-older.log"}) {
            String session = session(new File(context.getFilesDir(), name));
            if (text.isEmpty()) text = session;
            // Two sessions back at most, and said so: the report may be about something else.
            if (STOPPED.matcher(session).find()) {
                text = session + (name.equals("game.log") ? "" : session.substring(session.lastIndexOf('\n', session.length() - 2) + 1)
                        .replaceFirst(" [VDIWEF] (\\S+) : .*", " E $1 : (Registro de una sesión anterior: " + name + ")"));
                break;
            }
        }
        boolean gameLog = !text.isEmpty();
        try {
            text += new String(gameLog ? logcat(0, "AndroidRuntime:E", "DEBUG:F", "libc:F", "*:S")
                    : logcat(0, "NFSU2:I", "DXVK:W", "AndroidRuntime:E", "DEBUG:F", "libc:F", "*:S"), StandardCharsets.UTF_8);
        } catch (IOException error) {
            text += error;
        }
        return text;
    }

    private static String session(File log) {
        StringBuilder text = new StringBuilder();
        if (!log.isFile() || log.length() == 0) return "";
        try (java.io.RandomAccessFile input = new java.io.RandomAccessFile(log, "r")) {
            long start = Math.max(0, input.length() - 512 * 1024);
            byte[] data = new byte[(int) (input.length() - start)];
            input.seek(start);
            input.readFully(data);
            String[] lines = new String(data, StandardCharsets.UTF_8).split("\n");
            for (int i = start > 0 ? 1 : 0; i < lines.length; i++) {
                // "11-06 10:12:25.274 I TAG: text"
                String[] parts = lines[i].split(" ", 4);
                int colon = parts.length < 4 ? -1 : parts[3].indexOf(": ");
                if (colon < 0) continue;
                text.append(parts[0]).append(' ').append(parts[1]).append(" 0 0 ").append(parts[2]).append(' ')
                        .append(parts[3], 0, colon).append(" : ").append(parts[3].substring(colon + 2)).append('\n');
            }
        } catch (IOException error) { return ""; }
        return text.toString();
    }

    // A session that ended badly.
    private static final java.util.regex.Pattern STOPPED = java.util.regex.Pattern.compile(
            "Guest crash: |Guest stall|integration boundary: (?!Guest requested ExitProcess)");
    // Lines that explain a stop, a stall or a missing piece of the Windows layer.
    private static final java.util.regex.Pattern KEY_LINE = java.util.regex.Pattern.compile(
            "Guest crash: |Guest registers: |Guest stack: |Guest native frames: |Guest read: |Guest missing files|boundary|pendiente"
            + "|nresolved|Guest stall|  thread |Language file |Fatal signal|abort|MessageBox|ReadFile short"
            + "| [EF] (?!libc|DEBUG)|#[01][0-9] pc [0-9a-f]+ .*libnfsu2");
    // Per-frame or per-file chatter that crowds out the useful part of the tail.
    private static final java.util.regex.Pattern NOISE = java.util.regex.Pattern.compile(
            "Guest file |touch DIK|Keyboard |D3D9 COM|Guest timer|Guest import|Guest LoadLibrary|VirtualProtect|presentation|Audio producer|Audio mix"
            + "|Audio health|SetActionMap|Bridge ms/frame|Surface Release|DirectInput|DirectSound|Registry |online (thread|native)|Presented frames|minimap |Minimap"
            + "|CPU DXT fallback|Movie .* missing|Input Acquire|Data directory|Winsock: trafico");
    // GitHub refuses the new-issue link past roughly 8 KB once it is URL-encoded.
    private static final int URL_BUDGET = 7500;

    /** "20:30:40.892 W text" from a threadtime line, to save room in the link. */
    private static String compact(String line) {
        if (line.contains(" pc ")) line = line.replaceAll("/data/app/\\S*/", "").replaceAll(" \\(BuildId: [0-9a-f]+\\)", "");
        String[] parts = line.trim().split("\\s+", 6);
        if (parts.length < 6) return line;
        String message = parts[5];
        int colon = message.indexOf(": ");
        // Error lines are for reading, not for filling the link with one of them.
        String text = parts[1] + " " + parts[4] + " " + (colon >= 0 ? message.substring(colon + 2) : message);
        return text.length() > 420 ? text.substring(0, 420) + "…" : text;
    }

    /** Lines that only differ in their time or numbers become one, with how often it came. */
    private static List<String> distinct(List<String> lines) {
        java.util.LinkedHashMap<String, Integer> count = new java.util.LinkedHashMap<>();
        java.util.HashMap<String, String> last = new java.util.HashMap<>();
        for (String line : lines) {
            String text = line.length() > 13 ? line.substring(13) : line;
            // Crash data and stack lines are different on purpose.
            String key = text.contains("Guest ") || text.contains(" pc ") || text.contains("  thread ") ? text : text.replaceAll("[0-9a-f]*[0-9][0-9a-f]*", "#");
            Integer seen = count.remove(key);
            count.put(key, seen == null ? 1 : seen + 1);
            last.put(key, line);
        }
        List<String> result = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, Integer> entry : count.entrySet())
            result.add(last.get(entry.getKey()) + (entry.getValue() > 1 ? " (x" + entry.getValue() + ")" : ""));
        return result;
    }

    private static <T> List<T> last(List<T> list, int count) {
        return list.size() <= count ? list : new java.util.ArrayList<>(list.subList(list.size() - count, list.size()));
    }

    /** The errors of the last session, its last frame and its last lines. */
    private static final class ErrorLog {
        final List<String> errors, tail;
        final String frame;
        ErrorLog(Context context) {
            List<String> key = new java.util.ArrayList<>(), rest = new java.util.ArrayList<>();
            String lastFrame = null;
            String log = logTail(context);
            // Our own crash lines say more in less room than Android's dump of the same crash.
            boolean ours = log.contains("Guest native frames: ");
            for (String line : log.split("\n")) {
                if (line.contains("presentation")) { lastFrame = compact(line); continue; }
                if (ours && (line.contains(" DEBUG ") || line.contains("DEBUG   :") || line.contains("Fatal signal"))) continue;
                if (KEY_LINE.matcher(line).find() || line.contains("AndroidRuntime")) key.add(compact(line));
                else if (line.contains(" NFSU2 ") && !NOISE.matcher(line).find()) rest.add(compact(line));
            }
            errors = last(distinct(key), 40);
            tail = distinct(rest);
            frame = lastFrame;
        }
        String text(int errorLines, int tailLines) {
            List<String> shownErrors = last(errors, errorLines), shownTail = last(tail, tailLines);
            return (shownErrors.isEmpty() ? "(sin líneas de error)" : String.join("\n", shownErrors))
                    + (frame == null ? "" : "\nÚltimo fotograma: " + frame)
                    + (shownTail.isEmpty() ? "" : "\n--- últimas líneas del juego ---\n" + String.join("\n", shownTail));
        }
    }

    /** The new-issue link with the error lines already written, and the longer log to paste. */
    static final class Issue {
        final Uri uri;
        final String log;
        Issue(Uri uri, String log) { this.uri = uri; this.log = log; }
    }

    static Issue issue(Context context, String crash) {
        ErrorLog log = new ErrorLog(context);
        String title = "[Android] " + Build.MODEL + ": " + (crash == null ? "" : "cierre inesperado");
        int errors = log.errors.size(), tail = Math.min(log.tail.size(), 40);
        while (true) {
            String body = "### Qué ocurrió\n" + (crash == null ? "" : crash + "\n") + "\n### Pasos para reproducirlo\n\n"
                    + "### Dispositivo\n" + summary(context)
                    + "\n### Resumen técnico\n```\n" + log.text(errors, tail) + "\n```\n";
            // Form encoding: a space is "+", not "%20", so about a fifth more log fits.
            String link = ISSUES + "?title=" + encode(title) + "&body=" + encode(body);
            if (link.length() <= URL_BUDGET || (tail == 0 && errors <= 1))
                return new Issue(Uri.parse(link), "```\n" + log.text(40, 300) + "\n```\n");
            if (tail > 0) tail = Math.max(0, tail - 3); else --errors;
        }
    }

    private static String encode(String text) {
        try { return java.net.URLEncoder.encode(text, "UTF-8"); }
        catch (java.io.UnsupportedEncodingException error) { throw new IllegalStateException(error); }
    }

    /** Copies the report to Download/NFSU2 (MediaStore: an app needs no permission for its own files). */
    static String saveToDownloads(Context context, File report) throws IOException {
        android.content.ContentValues values = new android.content.ContentValues();
        values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, report.getName());
        values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/NFSU2");
        android.content.ContentResolver resolver = context.getContentResolver();
        Uri target = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (target == null) throw new IOException("No se pudo crear el archivo en Descargas.");
        try (InputStream input = new java.io.FileInputStream(report);
             java.io.OutputStream output = resolver.openOutputStream(target, "w")) {
            if (output == null) throw new IOException("No se pudo escribir en Descargas.");
            byte[] buffer = new byte[65536];
            for (int n; (n = input.read(buffer)) != -1;) output.write(buffer, 0, n);
        } catch (IOException error) {
            resolver.delete(target, null, null);
            throw error;
        }
        return "Descargas/NFSU2/" + report.getName();
    }

    private static void add(ZipOutputStream zip, String name, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static byte[] readLimited(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        while (output.size() < LIMIT) {
            int count = input.read(buffer, 0, Math.min(buffer.length, LIMIT - output.size()));
            if (count < 0) break;
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    /** This app's main and crash log buffers (all processes of our uid); lines = 0 for the whole buffer. */
    private static byte[] logcat(int lines, String... filters) throws IOException {
        java.lang.Process process = null;
        try {
            List<String> command = new java.util.ArrayList<>(Arrays.asList("logcat", "-d", "-b", "main", "-b", "crash",
                    "-v", "threadtime", "--uid=" + Process.myUid()));
            if (lines > 0) { command.add("-t"); command.add(String.valueOf(lines)); }
            command.addAll(Arrays.asList(filters));
            // Android 11's logcat has no --uid (the report came back empty); an app only reads
            // its own uid's log there anyway.
            if (Build.VERSION.SDK_INT < 31) command.remove("--uid=" + Process.myUid());
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            java.lang.Process active = process;
            Thread timeout = new Thread(() -> {
                try { if (!active.waitFor(5, TimeUnit.SECONDS)) active.destroyForcibly(); }
                catch (InterruptedException ignored) { active.destroyForcibly(); Thread.currentThread().interrupt(); }
            }, "ReportLogcatTimeout");
            timeout.setDaemon(true);
            timeout.start();
            try (InputStream input = process.getInputStream()) { return readLimited(input); }
        } finally { if (process != null) process.destroy(); }
    }

    private static void addExitInfo(ZipOutputStream zip, ActivityManager manager, Context context) throws IOException {
        StringBuilder info = new StringBuilder();
        try {
            boolean traceAdded = false;
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons(context.getPackageName(), 0, 5)) {
                info.append(new Date(exit.getTimestamp())).append(' ').append(exit.getProcessName())
                        .append(" reason=").append(exit.getReason()).append(" status=").append(exit.getStatus())
                        .append(" description=").append(exit.getDescription()).append('\n');
                if (!traceAdded && (exit.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE
                        || exit.getReason() == ApplicationExitInfo.REASON_ANR)) {
                    try (InputStream trace = exit.getTraceInputStream()) {
                        if (trace != null) {
                            add(zip, exit.getReason() == ApplicationExitInfo.REASON_CRASH_NATIVE ? "native-crash.pb" : "anr-trace.txt",
                                    readLimited(trace));
                            traceAdded = true;
                        }
                    } catch (IOException error) { info.append("Traza no disponible: ").append(error).append('\n'); }
                }
            }
        } catch (RuntimeException error) { info.append(error); }
        add(zip, "cierres.txt", info.toString().getBytes(StandardCharsets.UTF_8));
    }
}
