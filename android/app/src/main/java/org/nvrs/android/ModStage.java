package org.nvrs.android;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** One import at a time. An old wizard must never finish or discard a newer upload. */
final class ModStage {
    final String token;
    final Path dir, archive;

    private ModStage(Path files, String token) {
        this.token = token;
        dir = files.resolve(".mod-upload").resolve(this.token);
        archive = dir.resolve(".mod-import.tmp");
    }

    static ModStage begin(Path files, String player) throws IOException {
        GameImport.deleteTree(files.resolve(".mod-upload"));
        return create(files, player);
    }

    static ModStage create(Path files, String player) throws IOException {
        ModStage stage = new ModStage(files, UUID.randomUUID().toString());
        Files.createDirectories(stage.dir);
        Files.write(stage.dir.resolve("player"), player.getBytes(StandardCharsets.UTF_8));
        return stage;
    }

    void reclaimOthers() throws IOException {
        try (java.nio.file.DirectoryStream<Path> stages = Files.newDirectoryStream(dir.getParent())) {
            for (Path other : stages) if (!dir.equals(other)) GameImport.deleteTree(other);
        }
    }

    static String backupTarget(String name) throws IOException {
        String prefix = PlayerDataPaths.TEMP_PREFIX + "oldmod-";
        int end = prefix.length() + 36;
        if (!name.startsWith(prefix) || name.length() <= end + 1 || name.charAt(end) != '-'
                || !validToken(name.substring(prefix.length(), end))) return null;
        String target = GameImport.checkedModName(name.substring(end + 1));
        return target.startsWith(".") ? null : target;
    }

    static boolean validToken(String token) {
        try { return token != null && UUID.fromString(token).toString().equals(token); }
        catch (IllegalArgumentException e) { return false; }
    }

    static ModStage open(Path files, String token) throws IOException {
        if (!validToken(token)) throw new IOException("Invalid installer ID.");
        ModStage stage = new ModStage(files, token);
        if (!Files.isRegularFile(stage.archive) && !Files.isRegularFile(stage.dir.resolve("conflict"))) {
            throw new IOException("Play or a new import cleared the installer. Choose the archive again.");
        }
        return stage;
    }

    void checkPlayer(String player) throws IOException {
        if (!player.equals(new String(Files.readAllBytes(dir.resolve("player")), StandardCharsets.UTF_8))) {
            throw new IOException("The Player data folder changed. Choose the archive again.");
        }
    }

    // The confirmation belongs to this extraction and this exact SAF document, not
    // whatever happens to occupy a similarly named folder after the dialog closes.
    void conflict(String name, String document) throws IOException {
        Files.write(dir.resolve("conflict"), (GameImport.checkedModName(name) + "\n" + document)
                .getBytes(StandardCharsets.UTF_8));
    }

    String replacementName() throws IOException {
        String[] parts = conflict();
        return GameImport.checkedModName(parts[0]);
    }

    void checkReplacement(String name, String document) throws IOException {
        String[] parts = conflict();
        if (!parts[0].equals(name) || !parts[1].equals(document)) {
            throw new IOException("The installed mod changed. Choose the archive again.");
        }
    }

    private String[] conflict() throws IOException {
        String[] parts = new String(Files.readAllBytes(dir.resolve("conflict")), StandardCharsets.UTF_8).split("\n", 2);
        if (parts.length != 2 || parts[1].isEmpty()) throw new IOException("Missing overwrite target.");
        return parts;
    }

    void discard() throws IOException { GameImport.deleteTree(dir); }
}
