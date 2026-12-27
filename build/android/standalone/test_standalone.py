"""Offline tests for standalone packaging assumptions and invalid inputs."""
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest
from zipfile import ZipFile

import standalone as cli


def sample_elf():
    image = bytearray(120)
    image[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<HH", image, 16, 3, 183)
    struct.pack_into("<Q", image, 32, 64)
    struct.pack_into("<HH", image, 54, 56, 1)
    struct.pack_into("<II6Q", image, 64, 1, 6, 0, 0, 0, 120, 5000, 4096)
    return image


def sample_game(apk, version):
    header = bytearray(48)
    header[8:12] = (22).to_bytes(4, "big")
    apk.writestr(cli.MANAGERS, header + version.encode() + b"\0")
    apk.writestr(cli.IL2CPP, sample_elf())
    for name in ("classes.dex", "classes2.dex", cli.ARM64 + "libmain.so", cli.ARM64 + "libunity.so", cli.METADATA):
        apk.writestr(name, b"fixture")


def sample_cache(path, info):
    with ZipFile(path, "w") as z:
        z.writestr("inputs.json", json.dumps(info))
        z.writestr("Assembly-CSharp.dll", b"game interop")
        z.writestr("UnityEngine.CoreModule.dll", b"unity interop")


class StandaloneTests(unittest.TestCase):
    def test_output_does_not_replace_an_existing_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            source, destination = Path(tmp) / "build", Path(tmp) / "game.apk"
            source.write_bytes(b"new")
            destination.write_bytes(b"previous")
            with self.assertRaises(FileExistsError):
                cli.publish_file(source, destination)
            self.assertEqual(destination.read_bytes(), b"previous")

    def test_pool_is_aligned_and_changes_only_memsz(self):
        image = sample_elf()
        before = bytes(image)
        cli.reserve_pool(image)
        self.assertEqual(before[:104], image[:104])
        self.assertEqual(before[112:], image[112:])
        self.assertEqual(struct.unpack_from("<Q", image, 104)[0], 16384 + 1024 * 1024)

    def test_bad_elf(self):
        for pos, value in [(18, 62), (54, 32), (64, 0), (68, 4), (96, 255)]:
            image = sample_elf()
            image[pos] = value
            with self.subTest(pos=pos), self.assertRaises(ValueError):
                cli.reserve_pool(image)

    def test_game_inputs(self):
        for version in ("6000.0.76f1", "2021.3.25f1"):
            with self.subTest(version=version), ZipFile(io.BytesIO(), "w") as z:
                sample_game(z, version)
                z.writestr(cli.MANIFEST, b"manifest")
                z.writestr("resources.arsc", b"resources")
                self.assertEqual(cli.inspect_game(z), version)
                self.assertEqual(cli.next_dex(z), "classes3.dex")
                z.writestr("classes3.dex", b"dex")
                self.assertEqual(cli.next_dex(z), "classes4.dex")
                z.writestr("classes5.dex", b"dex")
                with self.assertRaisesRegex(ValueError, "contiguous"):
                    cli.next_dex(z)
                z.writestr(cli.ARM64 + "libgadget.so", b"gadget")
                with self.assertRaisesRegex(ValueError, "original"):
                    cli.inspect_game(z)

    def test_payload(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            runtime, cache = root / "runtime.zip", root / "interop.zip"
            with ZipFile(runtime, "w") as z:
                z.writestr("core/BepInEx.Core.dll", b"runtime")
                z.writestr("config/BepInEx.cfg", b"DumpDummyAssemblies = true")
                z.writestr("plugins/.keep", b"")
            info = {"apk": "game", "runtime": "runtime", "generator": "generator"}
            sample_cache(cache, info)

            for key in info:
                with self.subTest(key=key), self.assertRaisesRegex(ValueError, "cache"):
                    cli.payload(runtime, cache, {**info, key: "other"}, [], root / key)

            dll = root / "Updater.dll"
            dll.write_bytes(b"updater")
            plugin = root / "plugin.zip"
            for i, name in enumerate(("BepInEx/core/Unauthorized.dll", "BepInEx/plugins/../test",
                                      "BepInEx/plugins//etc", "BepInEx/plugins/updater.dll")):
                with ZipFile(plugin, "w") as z:
                    z.writestr(name, b"invalid")
                with self.subTest(name=name), self.assertRaises(ValueError):
                    cli.payload(runtime, cache, info, [dll, plugin], root / str(i))

            with ZipFile(plugin, "w") as z:
                z.writestr("BepInEx/plugins/font/notosanscjktc", b"android")
            output = root / "payload.zip"
            cli.payload(runtime, cache, info, [dll, plugin], output)
            with ZipFile(output) as z:
                self.assertEqual(z.read("BepInEx/plugins/Updater.dll"), b"updater")
                self.assertEqual(z.read("BepInEx/plugins/font/notosanscjktc"), b"android")
                self.assertEqual(z.read("BepInEx/config/BepInEx.cfg"), b"DumpDummyAssemblies = false")
                self.assertNotIn("BepInEx/plugins/.keep", z.namelist())


if __name__ == "__main__":
    unittest.main()
