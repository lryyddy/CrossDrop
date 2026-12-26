"""Verify ML Kit's reflection entry points in an actual minified APK, offline."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("build_tools", type=Path, help="Android SDK build-tools directory")
    args = parser.parse_args()
    suffix = ".exe" if os.name == "nt" else ""
    aapt = args.build_tools.resolve() / ("aapt" + suffix)
    dexdump = args.build_tools.resolve() / ("dexdump" + suffix)
    required = {
        "com.google.mlkit.common.internal.CommonComponentRegistrar",
        "com.google.mlkit.vision.common.internal.VisionCommonRegistrar",
        "com.google.mlkit.vision.barcode.internal.BarcodeRegistrar",
    }
    public_ctors = set()
    with zipfile.ZipFile(args.apk) as apk, tempfile.TemporaryDirectory() as work:
        manifest = subprocess.check_output(
            [aapt, "dump", "xmltree", args.apk.resolve().name, "AndroidManifest.xml"],
            cwd=args.apk.resolve().parent,
        )
        registrars = set(re.findall(
            rb"com\.google\.firebase\.components:(com\.google\.mlkit\.[\w.]+Registrar)", manifest
        ))
        declared = {name.decode("ascii") for name in registrars}
        if required - declared:
            raise SystemExit("Missing registrar metadata: " + ", ".join(sorted(required - declared)))

        for name in apk.namelist():
            if not re.fullmatch(r"classes\d*\.dex", name):
                continue
            # The Windows dexdump tool cannot always map a compressed DEX inside a ZIP.
            apk.extract(name, work)
            xml = subprocess.check_output([dexdump, "-l", "xml", "-e", name], cwd=work)
            for ctor in ET.fromstring(xml).iter("constructor"):
                if ctor.get("visibility") == "public" and ctor.find("parameter") is None:
                    public_ctors.add(ctor.get("type"))

    required = declared | {
        "com.google.mlkit.vision.barcode.bundled.internal.ThickBarcodeScannerCreator",
        "androidx.camera.camera2.Camera2Config$DefaultProvider",
    }
    missing = required - public_ctors
    for name in sorted(required):
        print("MISSING" if name in missing else "OK", name + "()")
    if missing:
        raise SystemExit("Missing public zero-argument constructors: " + str(len(missing)))


if __name__ == "__main__":
    main()
