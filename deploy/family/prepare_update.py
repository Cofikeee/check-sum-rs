"""Stage one signed APK and publish the matching manifest last."""
from hashlib import file_digest
import json
import os
from pathlib import Path
import re
from shutil import copyfile

ROOT = Path(__file__).resolve().parents[2]


def prepare(root=ROOT):
    source = root / "android/app/build/outputs/apk/release"
    metadata = json.loads((source / "output-metadata.json").read_text())
    element, = metadata["elements"]
    code, name = element["versionCode"], element["versionName"]
    if (metadata["variantName"] != "release" or metadata["applicationId"] != "rs.checksum" or type(code) is not int or code <= 0
            or not re.fullmatch(r"\d+(?:\.\d+){1,3}", name)
            or element["outputFile"] != "app-release.apk"):
        raise ValueError("Проверь пакет и версию APK")
    target = root / "android-updates"
    target.mkdir(exist_ok=True)
    temp = target / f"{code}.tmp"
    copyfile(source / "app-release.apk", temp)
    with temp.open("rb") as stream:
        digest = file_digest(stream, "sha256").hexdigest()
    release = dict(code=code, name=name, sha256=digest, size=temp.stat().st_size)
    os.replace(temp, target / f"{code}.apk")
    temp.write_text(json.dumps(release) + "\n")
    os.replace(temp, target / "latest.json")
    return release


if __name__ == "__main__":
    print(prepare())
