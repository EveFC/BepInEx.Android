package com.bepinex.android.tools;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Properties;
import java.util.zip.ZipFile;

/** Exercise the launcher against the synthetic APK built by verify_release.py. */
public final class PayloadTest {
    public static void main(String[] args) throws Exception {
        try (ZipFile apk = new ZipFile(args[0])) {
            Payload.Assets assets = name -> apk.getInputStream(apk.getEntry("assets/" + name));
            checkMigration(assets, Path.of(args[1]).toFile().getCanonicalFile());
        }
    }

    private static void checkMigration(Payload.Assets assets, File work) throws Exception {
        File dir = new File(work, "standalone");
        File files = new File(work, "Android/data/org.example.fixture/files");
        File shared = new File(work, "BepInEx_Android/org.example.fixture/BepInEx");
        Path target = files.toPath().resolve("BepInEx");
        String id = Payload.properties(assets, "standalone.properties").getProperty("id");

        Payload.Storage internal = Payload.selectStorage(dir, null, null);
        Payload.prepare(assets, dir, internal, id, 4096);
        assert internal.root.equals(new File(dir, "BepInEx"));
        assert new File(dir, "private.properties").isFile();
        Path source = internal.root.toPath();
        Files.writeString(source.resolve("config/user.cfg"), "internal");
        Files.writeString(source.resolve("plugins/extra.dll"), "extra");
        Files.writeString(source.resolve("plugins/partial.tmp"), "incomplete");
        Files.createDirectories(source.resolve("patchers/nested"));
        Files.writeString(source.resolve("patchers/nested/user.dll"), "patch");
        Files.writeString(source.resolve("core/obsolete.dll"), "old");

        Files.createDirectories(files.toPath());
        Files.createFile(target);
        assert Payload.selectStorage(dir, files, null).root.equals(internal.root);
        Files.delete(target);
        assert Payload.selectStorage(dir, files, shared).importFrom.equals(internal.root);
        assert !Files.exists(target);

        Files.createDirectories(target.resolve("config"));
        Files.writeString(target.resolve("config/user.cfg"), "external");

        // A pre-existing destination can have the same bytes as an old bundled plugin.
        String plugin = "plugins/Fixture.dll";
        Files.writeString(source.resolve(plugin), "previous");
        Files.createDirectories(target.resolve("plugins"));
        Files.copy(source.resolve(plugin), target.resolve(plugin));
        Properties old = new Properties();
        try (var in = Files.newInputStream(internal.receipt.toPath())) { old.load(in); }
        old.setProperty(plugin, Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source.resolve(plugin)))));
        try (var out = Files.newOutputStream(internal.receipt.toPath())) { old.store(out, null); }

        Payload.Storage app = Payload.selectStorage(dir, files, null);
        assert app.root.toPath().equals(target);
        assert app.importFrom.equals(internal.root);
        Payload.prepare(assets, dir, app, id, 4096);
        assert Files.readString(target.resolve(plugin)).equals("previous");
        assert Files.readString(target.resolve("config/user.cfg")).equals("external");
        assert Files.readString(source.resolve("config/user.cfg")).equals("internal");
        assert Files.readString(target.resolve("patchers/nested/user.dll")).equals("patch");
        assert Files.readString(target.resolve("plugins/extra.dll")).equals("extra");
        assert !Files.exists(target.resolve("plugins/partial.tmp"));
        assert !Files.exists(target.resolve("core/obsolete.dll"));
        assert new File(dir, "dotnet/System.Private.CoreLib.dll").isFile();
        assert new File(dir, "external.properties").isFile();

        Files.delete(target.resolve("plugins/extra.dll"));
        app = Payload.selectStorage(dir, files, null);
        assert app.importFrom == null;
        int installed = Payload.prepare(assets, dir, app, id, 4096);
        assert installed == 0 && !Files.exists(target.resolve("plugins/extra.dll"));

        Payload.Storage firstShared = Payload.selectStorage(dir, files, shared);
        assert firstShared.importFrom.equals(app.root);
        Payload.prepare(assets, dir, firstShared, id, 4096);
        assert Files.readString(shared.toPath().resolve("config/user.cfg")).equals("external");
        assert !new File(shared, "plugins/extra.dll").exists();
        assert new File(dir, "shared.properties").isFile();
        assert Payload.selectStorage(dir, files, shared).importFrom == null;
    }
}
