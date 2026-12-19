package org.nvrs.android;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.Pattern;

/**
 * App-private driver installs and next-launch selection; the launcher never
 * dlopens them.
 */
final class DriverStore {
    static final String TAG = "nv-rs";
    private static final String TRIAL = "starting";
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern DEBUG = Pattern.compile("[A-Za-z0-9_,+-]{0,256}");
    static final LauncherWork.Results<String> CHANGES = new LauncherWork.Results<>();
    private final Context context;
    private final File root;

    DriverStore(Context activity) {
        context = activity.getApplicationContext();
        root = new File(context.getFilesDir(), "gpu-drivers");
    }

    String unavailable() {
        if (Build.VERSION.SDK_INT < 28 || !android.os.Process.is64Bit()
                || !Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")
                || !new File("/dev/kgsl-3d0").exists()) {
            return "Custom drivers require a 64-bit Adreno (KGSL) device on Android 9 or later.";
        }
        File hooks = new File(context.getApplicationInfo().nativeLibraryDir);
        for (String name : new String[] { "libadrenotools.so", "libmain_hook.so", "libhook_impl.so" }) {
            if (!new File(hooks, name).isFile())
                return "The installed APK is missing GPU loader libraries. Update to the current nv-rs APK.";
        }
        return null;
    }

    static final class Package {
        final File dir;
        final String name, version, author, library;

        Package(File dir, int sdk) throws IOException {
            this.dir = dir;
            try {
                JSONObject meta = new JSONObject(text(new File(dir, "meta.json"), DriverArchive.MAX_METADATA));
                if (integer(meta, "schemaVersion") != 1)
                    throw new IOException("Unsupported driver package (expected schemaVersion 1).");
                name = field(meta, "name");
                version = field(meta, "driverVersion");
                author = meta.has("author") ? field(meta, "author") : "";
                library = field(meta, "libraryName");
                int required = integer(meta, "minApi");
                if (required < 1 || required > sdk)
                    throw new IOException("Unsupported minApi: " + required + ".");
                if (!DriverArchive.libraryName(library))
                    throw new IOException("Invalid libraryName in meta.json.");
                if (!new File(dir, library).isFile())
                    throw new IOException("Missing driver library: " + library + ".");
            } catch (JSONException e) {
                throw new IOException("Invalid meta.json: " + e.getMessage() + ".", e);
            }
        }

        private static int integer(JSONObject meta, String key) throws JSONException {
            Object value = meta.get(key);
            if (!(value instanceof Integer))
                throw new JSONException(key + " must be an integer");
            return (Integer) value;
        }

        private static String field(JSONObject meta, String key) throws JSONException {
            Object value = meta.get(key);
            if (!(value instanceof String))
                throw new JSONException(key + " must be text");
            String s = ((String) value).trim();
            if (s.isEmpty() || s.length() > 160 || s.codePoints().anyMatch(Character::isISOControl)) {
                throw new JSONException("Invalid " + key);
            }
            return s;
        }

        String title() {
            return name + " · " + version + (author.isEmpty() ? "" : " · " + author);
        }

        File trial() {
            return new File(dir, TRIAL);
        }
    }

    LauncherWork.Operation<String> installAsync(Uri uri) {
        return change("Checking driver package…", op -> {
            if (uri == null) throw new IOException("No driver ZIP was selected.");
            try {
                return "Imported " + install(uri).title() + ". Use Choose driver to enable it.";
            } catch (IOException | RuntimeException e) {
                throw new IOException("Import failed: " + LauncherWork.message(e), e);
            }
        });
    }

    LauncherWork.Operation<String> selectAsync(Package driver) {
        return change("Saving driver selection…", op -> {
            select(driver);
            return "Driver selection saved.";
        });
    }

    LauncherWork.Operation<String> debugAsync(Package driver, String flags) {
        return change("Saving driver flags…", op -> {
            debug(driver, flags);
            return "Turnip flags saved for the next launch.";
        });
    }

    LauncherWork.Operation<String> removeAsync(Package driver) {
        return change("Removing driver package…", op -> {
            remove(driver);
            return "Driver package removed.";
        });
    }

    private static LauncherWork.Operation<String> change(String status, LauncherWork.Task<String> task) {
        return CHANGES.keep(LauncherWork.start(LauncherWork.Kind.DRIVER, status, task));
    }

    private Package install(Uri uri) throws IOException {
        ensureRoot();
        File stage = Files.createTempDirectory(root.toPath(), ".import-").toFile();
        try {
            File zip = new File(stage, "archive.zip");
            File unpacked = new File(stage, "package");
            if (!unpacked.mkdir())
                throw new IOException("Could not stage driver package.");
            try (InputStream input = context.getContentResolver().openInputStream(uri);
                    OutputStream output = new FileOutputStream(zip)) {
                if (input == null)
                    throw new IOException("Could not open driver ZIP.");
                DriverArchive.copy(input, output, DriverArchive.MAX_BYTES, null);
            }
            DriverArchive.unpack(zip, unpacked);
            Package checked = new Package(unpacked, Build.VERSION.SDK_INT);
            DriverArchive.checkElf(new File(unpacked, checked.library), true);
            File dir = new File(root, UUID.randomUUID().toString().replace("-", ""));
            rename(unpacked, dir);
            return new Package(dir, Build.VERSION.SDK_INT);
        } finally {
            deleteTree(stage);
        }
    }

    List<Package> installed() {
        List<Package> result = new ArrayList<>();
        File[] children = root.listFiles();
        if (children != null)
            for (File child : children) {
                if (!ID.matcher(child.getName()).matches())
                    continue;
                try {
                    result.add(new Package(child, Build.VERSION.SDK_INT));
                } catch (IOException e) {
                    Log.w(TAG, "Unreadable driver package: " + child.getName(), e);
                }
            }
        result.sort(Comparator.comparing(Package::title, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    Package selected() throws IOException {
        File selection = new File(root, "selected");
        if (!selection.isFile())
            return null;
        String id = text(selection, 32);
        if (id.isEmpty())
            return null;
        if (!ID.matcher(id).matches())
            throw new IOException("Invalid driver selection.");
        return new Package(new File(root, id), Build.VERSION.SDK_INT);
    }

    void select(Package driver) throws IOException {
        ensureRoot();
        // Selecting an interrupted package again explicitly retries it. Do not clear
        // the trial
        // of a driver that might still be starting in another process.
        if (driver != null && driver.trial().exists()) {
            try (Guard ignored = requireIdle()) {
                Files.deleteIfExists(driver.trial().toPath());
            }
        }
        replace(new File(root, "selected"), driver == null ? "" : driver.dir.getName());
    }

    void remove(Package driver) throws IOException {
        try (Guard ignored = requireIdle()) {
            // Stock selection must survive even if deleting files fails partway through.
            select(null);
            File trash = Files.createTempDirectory(root.toPath(), ".remove-").toFile();
            try {
                rename(driver.dir, new File(trash, "package"));
            } finally {
                deleteTree(trash);
            }
        }
    }

    String debug(Package driver) throws IOException {
        File file = new File(driver.dir, "tu-debug");
        String value = file.isFile() ? text(file, 256).trim() : "";
        if (!DEBUG.matcher(value).matches())
            throw new IOException("Invalid TU_DEBUG flags. Use comma-separated flags.");
        return value;
    }

    static boolean validDebug(String value) { return DEBUG.matcher(value).matches(); }

    private void debug(Package driver, String value) throws IOException {
        if (!validDebug(value))
            throw new IOException("Use comma-separated TU_DEBUG flags, or leave it blank.");
        replace(new File(driver.dir, "tu-debug"), value);
    }

    String summary() {
        try {
            Package driver = selected();
            if (driver == null)
                return "Current GPU driver: Stock";
            if (driver.trial().exists()) {
                try (Guard idle = tryGuard()) {
                    if (idle != null && driver.trial().exists()) {
                        return "GPU driver: Stock on next launch. " + driver.title()
                                + " failed to start. Select it again in Settings to retry.";
                    }
                }
            }
            return "GPU driver selected: " + driver.title();
        } catch (IOException e) {
            return "Current GPU driver: Stock. " + e.getMessage();
        }
    }

    /**
     * Called once, only in :game, before NativeActivity loads the engine. A
     * successful caller
     * holds the returned lock until process exit, so an active package cannot be
     * removed.
     */
    Guard prepareGame() {
        Guard guard = null;
        try {
            if (selected() == null)
                return null;
            String unsupported = unavailable();
            if (unsupported != null)
                throw new IOException(unsupported);
            guard = requireIdle();
            Package driver = selected(); // Re-read under lock in case it was removed.
            if (driver == null) {
                guard.close();
                return null;
            }
            if (driver.trial().exists())
                throw new IOException("Previous driver startup was interrupted. Select the driver again to retry.");
            String debug = debug(driver);
            if (!debug.isEmpty())
                Os.setenv("TU_DEBUG", debug, true);
            Os.setenv("NV_ANDROID_DRIVER_LIBRARY", driver.library, true);
            Os.setenv("NV_ANDROID_DRIVER_DIR", driver.dir.getAbsolutePath() + "/", true);
            Os.setenv("NV_ANDROID_DRIVER_HOOKS", context.getApplicationInfo().nativeLibraryDir + "/", true);
            Os.setenv("NV_ANDROID_DRIVER_TEMP", context.getCacheDir().getAbsolutePath() + "/", true);
            Os.setenv("NV_ANDROID_DRIVER_TRIAL", driver.trial().getAbsolutePath(), true);
            if (!driver.trial().createNewFile())
                throw new IOException("could not create driver trial marker");
            Log.i(TAG, "Trying Vulkan driver: " + driver.title() + "; TU_DEBUG="
                    + (debug.isEmpty() ? "(default)" : debug));
            return guard;
        } catch (IOException | ErrnoException e) {
            try {
                Os.unsetenv("NV_ANDROID_DRIVER_DIR");
            } catch (ErrnoException unexpected) {
                Log.e(TAG, "Could not clear custom Vulkan configuration", unexpected);
            }
            if (guard != null)
                try {
                    guard.close();
                } catch (IOException ignored) {
                }
            Log.w(TAG, "Using stock Vulkan: " + e.getMessage());
            return null;
        }
    }

    private Guard requireIdle() throws IOException {
        Guard guard = tryGuard();
        if (guard == null)
            throw new IOException("Exit the game before retrying or removing a driver.");
        return guard;
    }

    private Guard tryGuard() throws IOException {
        ensureRoot();
        RandomAccessFile file = new RandomAccessFile(new File(root, "in-use"), "rw");
        try {
            FileLock lock = file.getChannel().tryLock();
            if (lock != null)
                return new Guard(file, lock);
        } catch (OverlappingFileLockException ignored) {
            // A concurrent call in this process already holds it.
        } catch (IOException e) {
            file.close();
            throw e;
        }
        file.close();
        return null;
    }

    static final class Guard implements Closeable {
        private final RandomAccessFile file;
        private final FileLock lock;

        Guard(RandomAccessFile file, FileLock lock) {
            this.file = file;
            this.lock = lock;
        }

        @Override
        public void close() throws IOException {
            try {
                lock.release();
            } finally {
                file.close();
            }
        }
    }

    private void ensureRoot() throws IOException {
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory())
            throw new IOException("Could not create driver store.");
    }

    private static String text(File file, int max) throws IOException {
        try (FileInputStream input = new FileInputStream(file);
                ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            DriverArchive.copy(input, output, max, null);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void replace(File file, String value) throws IOException {
        File temp = File.createTempFile(".write-", ".tmp", file.getParentFile());
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(value.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            rename(temp, file);
        } finally {
            Files.deleteIfExists(temp.toPath());
        }
    }

    private static void rename(File from, File to) throws IOException {
        try {
            Os.rename(from.getAbsolutePath(), to.getAbsolutePath());
        } catch (ErrnoException e) {
            throw new IOException("Could not publish driver files: " + e.getMessage() + ".", e);
        }
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null)
            for (File child : children)
                deleteTree(child);
        if (!file.delete())
            Log.w(TAG, "Could not clean driver staging file: " + file.getName());
    }
}
