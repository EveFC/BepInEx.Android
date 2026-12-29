package com.bepinex.android.tools;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class Payload {
    private static final String PREFIX = "BepInEx/";

    interface Assets {
        InputStream open(String name) throws IOException;
    }

    static final class Storage {
        final String mode;
        final File root, receipt, importFrom;

        Storage(String mode, File root, File receipt, File source) {
            this.mode = mode;
            this.root = root;
            this.receipt = receipt;
            this.importFrom = !receipt.isFile() && source != null && source.isDirectory()
                && !Files.isSymbolicLink(source.toPath()) ? source : null;
        }
    }

    static Storage selectStorage(File dir, File externalFiles, File shared) {
        File internal = new File(dir, "BepInEx");
        File external = externalFiles == null ? null : new File(externalFiles, "BepInEx");
        File externalReceipt = new File(dir, "external.properties");

        if (shared != null) {
            // An upgrade can go straight to shared mode before the first private migration.
            File source = external != null && externalReceipt.isFile() ? external : internal;
            return new Storage("shared", shared, new File(dir, "shared.properties"), source);
        }

        if (external != null) {
            try {
                if (external.getCanonicalFile().equals(external.getAbsoluteFile()) &&
                        (external.isDirectory() || external.mkdirs()) && external.canWrite())
                    return new Storage("private", external, externalReceipt, internal);
            } catch (IOException | SecurityException ignored) { }
        }
        return new Storage("internal", internal, new File(dir, "private.properties"), null);
    }

    static Properties properties(Assets assets, String asset) throws IOException {
        Properties p = new Properties();
        try (InputStream stream = assets.open(asset)) { p.load(stream); }
        return p;
    }

    private static Properties readReceipt(File file) throws IOException {
        Properties p = new Properties();
        if (file.isFile()) {
            try (InputStream in = new FileInputStream(file)) { p.load(in); }
        }
        return p;
    }

    static int prepare(Assets assets, File dir, Storage storage, String id, long page)
            throws Exception {
        File bep = storage.root;
        File dotnet = new File(dir, "dotnet");
        String version = id + "-" + page;
        File marker = new File(dir, "platform.version");
        if (!marker.isFile() || !version.equals(new String(Files.readAllBytes(marker.toPath()), "UTF-8"))
                || !new File(dotnet, "System.Private.CoreLib.dll").isFile()
                || !new File(dir, "bin/Data/Managed/Metadata/global-metadata.dat").isFile()
                || !new File(dir, "bin/Data/globalgamemanagers").isFile()) {
            extract(assets, "bep-dotnet.zip", dotnet, null);
            for (String name : new String[]{"bin/Data/Managed/Metadata/global-metadata.dat",
                                           "bin/Data/globalgamemanagers"}) {
                try (InputStream in = assets.open(name)) { install(in, child(dir, name)); }
            }
            install(new ByteArrayInputStream(version.getBytes("UTF-8")), marker);
        }

        Properties bundled = properties(assets, "bep-files.properties");
        Properties previous = readReceipt(storage.receipt);
        if (storage.importFrom != null) {
            // The old receipt describes only the source. Never use it to replace a destination file.
            Properties legacy = storage.mode.equals("private")
                ? readReceipt(new File(dir, "private.properties")) : new Properties();
            for (String name : new String[]{"config", "plugins", "patchers"}) {
                migrate(storage.importFrom, bep, name, legacy, bundled);
            }
        }

        Set<String> changes = new HashSet<>();
        for (String name : bundled.stringPropertyNames()) {
            File file = child(bep, name);
            if (!file.isFile()) {
                changes.add(name);
            } else if (name.startsWith("core/") || name.startsWith("interop/")) {
                // Never trust a shared marker for the runtime and generated assemblies.
                if (!bundled.getProperty(name).equals(digest(file))) changes.add(name);
            } else if (shouldUpdatePlugin(name, file, previous, bundled)) {
                changes.add(name);
            }
        }

        int installed = changes.size();
        boolean update = !version.equals(previous.getProperty("version")) || installed > 0;
        if (installed > 0) extract(assets, "bep-runtime.zip", bep, changes);

        File hash = child(bep, "interop/assembly-hash.txt");
        if (update || !hash.isFile()) {
            try (InputStream in = assets.open("bep-hash-" + page)) { install(in, hash); }
        }
        if (update) {
            bundled.setProperty("version", version);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            bundled.store(data, null);
            install(new ByteArrayInputStream(data.toByteArray()), storage.receipt);
        }
        return installed;
    }

    private static File child(File root, String name) throws IOException {
        File file = new File(root, name);
        if (!file.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator))
            throw new IOException("Invalid payload path: " + name);
        return file;
    }

    // Only replace an unmodified factory plugin. Preserve user installs and updater downloads.
    private static boolean shouldUpdatePlugin(String name, File file, Properties previous, Properties bundled)
            throws Exception {
        String old = previous.getProperty(name);
        return name.startsWith("plugins/") && old != null && bundled.containsKey(name)
            && !old.equals(bundled.getProperty(name)) && old.equals(digest(file));
    }

    private static void migrate(File source, File dest, String name, Properties previous, Properties bundled)
            throws Exception {
        if (Files.isSymbolicLink(new File(source, name).toPath())) return;
        File from = child(source, name);
        if (from.isDirectory()) {
            String[] entries = from.list();
            if (entries == null) throw new IOException("Cannot list " + name);
            for (String entry : entries) migrate(source, dest, name + "/" + entry, previous, bundled);
        } else if (from.isFile() && !name.endsWith(".tmp")) {
            File to = child(dest, name);
            if (!to.exists() && !shouldUpdatePlugin(name, from, previous, bundled)) {
                try (InputStream in = new FileInputStream(from)) { install(in, to); }
            }
        }
    }

    private static String digest(File file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[65536];
        try (InputStream in = new FileInputStream(file)) {
            for (int n; (n = in.read(buf)) != -1;) sha.update(buf, 0, n);
        }
        return Base64.getEncoder().encodeToString(sha.digest());
    }

    private static void extract(Assets assets, String asset, File root, Set<String> changes) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(assets.open(asset)))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (changes != null) {
                    if (!name.startsWith(PREFIX)) throw new IOException("Unexpected payload entry");
                    name = name.substring(PREFIX.length());
                    if (!changes.remove(name)) continue;
                }
                install(zip, child(root, name));
            }
        }
        if (changes != null && !changes.isEmpty()) throw new IOException("Incomplete payload");
    }

    private static void install(InputStream in, File dest) throws IOException {
        File parent = dest.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
        File tmp = File.createTempFile(".bep-", ".tmp", parent);
        try {
            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp))) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) != -1;) out.write(buf, 0, n);
            }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            tmp.delete();
        }
    }
}
