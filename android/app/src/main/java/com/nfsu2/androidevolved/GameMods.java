package com.nfsu2.androidevolved;

import android.os.Environment;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The mods folder (<game folder>/mods): each mod in its own folder, laid out like the game folder. The game
 * reads a mod's copy of a file instead of the original (game_mods.h in the native runtime); the game folder
 * itself is never changed. Only data files work: .asi, .dll and .exe files are program code the lifted
 * speed2.exe cannot run.
 */
final class GameMods {
    private GameMods() {}

    static File gameRoot() { return new File(Environment.getExternalStorageDirectory(), "nfsu2"); }
    static File folder() { return new File(gameRoot(), "mods"); }

    private static String folded(String name) { return name.toLowerCase(Locale.ROOT); }

    private static Set<String> gameNames() {
        Set<String> names = new HashSet<>();
        String[] entries = gameRoot().list();
        if (entries != null) for (String entry : entries) names.add(folded(entry));
        return names;
    }

    /** Creates the folder and its instructions, so players find where mods go. */
    static void prepare() {
        File folder = folder();
        if (!folder.isDirectory() && !folder.mkdirs()) return;
        File readme = new File(folder, "LEEME.txt");
        if (readme.exists()) return;
        try (FileOutputStream output = new FileOutputStream(readme)) { output.write(README.getBytes(StandardCharsets.UTF_8)); }
        catch (Exception ignored) { }
    }

    /** Mod names in load order (a later one wins); "(mods)" stands for game folders copied straight into mods/. */
    static List<String> names() {
        List<String> names = new ArrayList<>();
        File[] entries = folder().listFiles();
        if (entries == null) return names;
        Set<String> game = gameNames();
        boolean loose = false;
        for (File entry : entries) {
            if (game.contains(folded(entry.getName()))) loose = true;
            else if (entry.isDirectory() && hasFiles(entry, 0)) names.add(entry.getName());
        }
        names.sort((a, b) -> folded(a).compareTo(folded(b)));
        if (loose) names.add(0, "(mods)");
        return names;
    }

    private static boolean hasFiles(File folder, int depth) {
        File[] entries = folder.listFiles();
        if (entries == null || depth > 8) return false;
        for (File entry : entries) if (entry.isFile() || hasFiles(entry, depth + 1)) return true;
        return false;
    }

    /** Program files in mods/ (.asi, .dll, .exe), relative to it; at most 12. */
    static List<String> unsupported() {
        List<String> found = new ArrayList<>();
        collect(folder(), "", found, 0);
        return found;
    }

    private static void collect(File folder, String prefix, List<String> found, int depth) {
        File[] entries = folder.listFiles();
        if (entries == null || depth > 8) return;
        Arrays.sort(entries);
        for (File entry : entries) {
            if (found.size() >= 12) return;
            String name = prefix + entry.getName();
            if (entry.isDirectory()) collect(entry, name + "/", found, depth + 1);
            else if (folded(name).endsWith(".asi") || folded(name).endsWith(".dll") || folded(name).endsWith(".exe")) found.add(name);
        }
    }

    /** One line for reports: the mods the game loads, and the files it cannot use. */
    static String describe(boolean enabled) {
        List<String> names = names();
        if (names.isEmpty()) return "ninguno";
        String text = (enabled ? "" : "desactivados; ") + String.join(", ", names);
        List<String> code = unsupported();
        return code.isEmpty() ? text : text + "; no compatibles: " + String.join(", ", code);
    }

    private static final String README =
            "Carpeta de mods de NFS Underground 2 Android Evolved\n\n"
            + "Pon cada mod en su propia carpeta dentro de esta, con la misma estructura que la carpeta del juego:\n"
            + "  mods/MiMod/CARS/...\n  mods/MiMod/GLOBAL/...\n"
            + "El juego lee los archivos del mod en lugar de los originales. La carpeta del juego no se modifica:\n"
            + "para quitar un mod, borra su carpeta, o desactiva los mods en las opciones del launcher.\n\n"
            + "- Si dos mods cambian el mismo archivo, gana el que va último por orden alfabético (usa 01_, 02_...).\n"
            + "- Si el mod viene dentro de otra carpeta (MiMod/Need for Speed/CARS/...), también funciona.\n"
            + "- Solo funcionan mods de archivos de datos: coches, texturas, vinilos, pistas, idiomas (.bin, .bun, .lzc...).\n"
            + "  Los mods con .asi, .dll o un .exe modificado no funcionan: el juego es una traducción del speed2.exe original.\n"
            + "- Si el juego se cierra con un mod, desactiva los mods y prueba de nuevo antes de reportarlo.\n\n"
            + "Mods folder. Put each mod in its own folder here, laid out like the game folder (mods/MyMod/CARS/...).\n"
            + "The game reads the mod's files instead of the originals; the game folder is not changed. When two mods\n"
            + "change the same file, the one whose name sorts last wins. Only data mods work: .asi, .dll and .exe\n"
            + "files cannot run. Turn mods off in the launcher options before reporting a crash.\n";
}
