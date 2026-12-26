package com.bepinex.android.tools;

import android.content.Context;
import android.util.Base64;
import android.util.Log;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class Payload {
    private static final String TAG = "NextBep";
    private static final String PREFIX = "BepInEx/";

    static Properties properties(Context app, String asset) throws IOException {
        Properties p = new Properties();
        try (InputStream stream = app.getAssets().open(asset)) { p.load(stream); }
        return p;
    }

    static void prepare(Context app, File dir, File bep, boolean shared, String id, long page)
            throws Exception {
        File privateBep = new File(dir, "BepInEx");
        File dotnet = new File(dir, "dotnet");
        String version = id + "-" + page;
        File marker = new File(dir, "platform.version");
        if (!marker.isFile() || !version.equals(new String(Files.readAllBytes(marker.toPath()), "UTF-8"))
                || !new File(dotnet, "System.Private.CoreLib.dll").isFile()
                || !new File(dir, "bin/Data/Managed/Metadata/global-metadata.dat").isFile()
                || !new File(dir, "bin/Data/globalgamemanagers").isFile()) {
            extract(app, "bep-dotnet.zip", dotnet, null);
            for (String name : new String[]{"bin/Data/Managed/Metadata/global-metadata.dat",
                                           "bin/Data/globalgamemanagers"}) {
                try (InputStream in = app.getAssets().open(name)) { install(in, child(dir, name)); }
            }
            install(new ByteArrayInputStream(version.getBytes("UTF-8")), marker);
        }

        // The two roots have independent private receipts. A previous private .ready
        // file cannot suppress the first shared extraction or a repair after deletion.
        File receipt = new File(dir, shared ? "shared.properties" : "private.properties");
        Properties previous = new Properties();
        if (receipt.isFile()) {
            try (InputStream in = new FileInputStream(receipt)) { previous.load(in); }
        }
        if (shared && !receipt.isFile() && privateBep.isDirectory()) {
            for (String name : new String[]{"config", "plugins", "patchers"}) {
                migrate(privateBep, bep, name);
            }
            Log.i(TAG, "Imported private settings and plugins without overwriting shared files");
        }

        Properties bundled = properties(app, "bep-files.properties");
        Set<String> changes = new HashSet<>();
        for (String name : bundled.stringPropertyNames()) {
            File file = child(bep, name);
            if (!file.isFile()) {
                changes.add(name);
            } else if (name.startsWith("core/") || name.startsWith("interop/")) {
                // Never trust a shared marker for the runtime and generated assemblies.
                if (!bundled.getProperty(name).equals(digest(file))) changes.add(name);
            } else if (name.startsWith("plugins/") && !bundled.getProperty(name).equals(previous.getProperty(name))
                    && previous.containsKey(name) && previous.getProperty(name).equals(digest(file))) {
                // Update a factory copy only. Preserve user installs and updater downloads.
                changes.add(name);
            }
        }
        boolean update = !version.equals(previous.getProperty("version")) || !changes.isEmpty();
        Log.i(TAG, "shared=" + shared + " files to install=" + changes.size());
        if (!changes.isEmpty()) extract(app, "bep-runtime.zip", bep, changes);

        File hash = child(bep, "interop/assembly-hash.txt");
        if (update || !hash.isFile()) {
            try (InputStream in = app.getAssets().open("bep-hash-" + page)) { install(in, hash); }
        }
        if (update) {
            bundled.setProperty("version", version);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            bundled.store(data, null);
            install(new ByteArrayInputStream(data.toByteArray()), receipt);
        }
    }

    private static File child(File root, String name) throws IOException {
        File file = new File(root, name);
        if (!file.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator))
            throw new IOException("Invalid payload path: " + name);
        return file;
    }

    private static void migrate(File source, File dest, String name) throws IOException {
        File from = child(source, name);
        if (Files.isSymbolicLink(from.toPath())) return;
        if (from.isDirectory()) {
            String[] entries = from.list();
            if (entries == null) throw new IOException("Cannot list " + name);
            for (String entry : entries) migrate(source, dest, name + "/" + entry);
        } else if (from.isFile() && !name.endsWith(".tmp")) {
            File to = child(dest, name);
            if (!to.exists()) {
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
        return Base64.encodeToString(sha.digest(), Base64.NO_WRAP);
    }

    private static void extract(Context app, String asset, File root, Set<String> changes) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(app.getAssets().open(asset)))) {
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
