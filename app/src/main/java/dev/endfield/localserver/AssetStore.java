package dev.endfield.localserver;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class AssetStore {
    private static final int MAX_ENTRIES = 25_000;
    private static final long MAX_FILE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024;
    private static final String STAGING_PREFIX = "incoming-";
    private static final String VERIFIED = ".lr-android-assets-verified";

    interface Preflight {
        void verify(Path directory) throws IOException, InterruptedException;
    }

    private final Path runtime;

    AssetStore(Context context) {
        runtime = context.getFilesDir().toPath().resolve("runtime");
    }

    Path runtime() {
        return runtime;
    }

    boolean ready() {
        return validTree(runtime.resolve("assets")) || validTree(runtime.resolve("assets.previous"));
    }

    void recover() throws IOException {
        Files.createDirectories(runtime);
        Path assets = runtime.resolve("assets");
        Path previous = runtime.resolve("assets.previous");
        if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.exists(assets, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(previous, assets, StandardCopyOption.ATOMIC_MOVE);
            } else {
                deleteTree(previous);
            }
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(runtime, STAGING_PREFIX + "*")) {
            for (Path entry : entries) deleteTree(entry);
        }
    }

    void install(Context context, Uri document, BooleanSupplier cancelled, Preflight preflight)
            throws IOException, InterruptedException {
        if (!"content".equals(document.getScheme())) {
            throw new IOException("Choose the assets ZIP in the Android file picker.");
        }
        recover();
        Path staging = Files.createTempDirectory(runtime, STAGING_PREFIX);
        try {
            try (InputStream input = context.getContentResolver().openInputStream(document)) {
                if (input == null) throw new IOException("The selected file could not be opened.");
                try {
                    extract(input, staging, cancelled);
                } catch (IllegalArgumentException failure) {
                    throw new IOException("The ZIP contains an invalid entry name.", failure);
                }
            }

            Path candidate = staging.resolve("assets");
            if (!Files.isRegularFile(candidate.resolve("database/catalog.json"))
                    || !Files.isRegularFile(candidate.resolve("configs/LocalServerPolicy.json"))) {
                throw new IOException("The archive is missing the runtime catalog or policy.");
            }

            checkCancelled(cancelled);
            preflight.verify(staging);
            checkCancelled(cancelled);
            Files.createFile(candidate.resolve(VERIFIED));

            Path assets = runtime.resolve("assets");
            Path previous = runtime.resolve("assets.previous");
            if (Files.exists(assets, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(assets, previous, StandardCopyOption.ATOMIC_MOVE);
            }
            try {
                Files.move(candidate, assets, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException failure) {
                if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.move(previous, assets, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException restoreFailure) {
                        failure.addSuppressed(restoreFailure);
                    }
                }
                throw failure;
            }
            // The new pack is committed. An interrupted cleanup is recovered on next start.
            try {
                deleteTree(previous);
            } catch (IOException ignored) {
                // Keeping the private backup is safe.
            }
        } finally {
            try {
                deleteTree(staging);
            } catch (IOException ignored) {
                // A leftover staging directory is never a server input.
            }
        }
    }

    private static boolean validTree(Path directory) {
        return Files.isRegularFile(directory.resolve(VERIFIED), LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(directory.resolve("database/catalog.json"))
                && Files.isRegularFile(directory.resolve("configs/LocalServerPolicy.json"));
    }

    private static void extract(InputStream input, Path staging, BooleanSupplier cancelled)
            throws IOException, InterruptedException {
        Set<String> paths = new HashSet<>();
        byte[] buffer = new byte[64 * 1024];
        long totalBytes = 0;
        int entries = 0;
        String stagingPrefix = staging.toFile().getCanonicalPath() + java.io.File.separator;
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(input))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                checkCancelled(cancelled);
                String name = checkedEntryName(entry);
                if (++entries > MAX_ENTRIES || !paths.add(name)) {
                    throw new IOException("The assets ZIP has duplicate entries or too many files.");
                }
                Path target = staging.resolve(name);
                if (!target.toFile().getCanonicalPath().startsWith(stagingPrefix)) {
                    throw new IOException("The assets ZIP contains an invalid path.");
                }
                if (entry.isDirectory()) {
                    if (zip.read() != -1) throw new IOException("A ZIP directory contains file data.");
                    Files.createDirectories(target);
                    continue;
                }

                Files.createDirectories(target.getParent());
                long fileBytes = 0;
                try (OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE)) {
                    for (int count; (count = zip.read(buffer)) != -1; ) {
                        checkCancelled(cancelled);
                        fileBytes += count;
                        totalBytes += count;
                        if (fileBytes > MAX_FILE_BYTES || totalBytes > MAX_TOTAL_BYTES) {
                            throw new IOException("The assets ZIP exceeds the supported size.");
                        }
                        output.write(buffer, 0, count);
                    }
                }
            }
        }
        if (entries == 0) throw new IOException("The selected ZIP is empty.");
    }

    private static String checkedEntryName(ZipEntry entry) throws IOException {
        String name = entry.getName();
        if (entry.isDirectory() && !name.isEmpty()) name = name.substring(0, name.length() - 1);
        if (name.length() > 512 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || (!name.startsWith("assets/") && !(entry.isDirectory() && "assets".equals(name)))
                || name.equals("assets/" + VERIFIED)) {
            throw new IOException("The ZIP must contain only the assets folder.");
        }
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IOException("The assets ZIP contains an invalid path.");
            }
            for (int i = 0; i < part.length(); i++) {
                if (Character.isISOControl(part.charAt(i))) {
                    throw new IOException("The assets ZIP contains an invalid filename.");
                }
            }
        }
        return name;
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws InterruptedException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> children = Files.newDirectoryStream(path)) {
                for (Path child : children) deleteTree(child);
            }
        }
        Files.deleteIfExists(path);
    }
}
