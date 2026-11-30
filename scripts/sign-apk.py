"""Sign an Android release APK using passwords read from a local file."""
import argparse
import os
from pathlib import Path
import re
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]


def read_passwords(path):
    text = path.read_text(encoding="utf-8-sig")
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    store = None
    key = None
    labels = {
        "密码": "store", "口令": "store", "password": "store", "keystorepassword": "store",
        "storepass": "store", "storepassword": "store", "keystore密码": "store",
        "keypass": "key", "keypassword": "key", "密钥密码": "key",
    }
    for line in lines:
        match = re.match(r"^([^:：=]+)\s*[:：=]\s*(.+)$", line) or re.match(r"^(\S+)\s+(.+)$",line)
        if not match:
            continue
        label = re.sub(r"\s+", "", match[1]).lower()
        if labels.get(label) == "store":
            store = match[2]
        elif labels.get(label) == "key":
            key = match[2]
    if store is None and len(lines) == 1:
        store = lines[0]
    if not store:
        raise ValueError("The password file must contain a password or a labelled store password")
    return store, key if key is not None else store


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--keystore", required=True, type=Path)
    parser.add_argument("--password-file", required=True, type=Path)
    parser.add_argument("--alias", required=True)
    parser.add_argument("--java", default=shutil.which("java"))
    parser.add_argument("--apksigner-jar", type=Path,
                        default=ROOT/"analysis/android-sdk/build-tools/36.0.0/lib/apksigner.jar")
    parser.add_argument("--overwrite", action="store_true")
    args = parser.parse_args()
    source = args.apk.resolve(strict=True)
    output = args.output.resolve()
    if not output.is_relative_to(ROOT) or output == source:
        raise ValueError("Use a separate output APK inside the project")
    if output.exists() and not args.overwrite:
        raise FileExistsError("The output APK already exists; select another output or use --overwrite")
    if not args.java:
        raise ValueError("A Java runtime is required")
    store, key = read_passwords(args.password_file.resolve(strict=True))
    environment = os.environ.copy()
    environment["OPENRIDE_SIGN_STORE_PASS"] = store
    environment["OPENRIDE_SIGN_KEY_PASS"] = key
    output.parent.mkdir(parents=True,exist_ok=True)
    tool = [args.java,"-cp",str(args.apksigner_jar.resolve(strict=True)),"com.android.apksigner.ApkSignerTool"]
    subprocess.run(tool + ["sign","--ks",str(args.keystore.resolve(strict=True)),"--ks-key-alias",args.alias,
                   "--ks-pass","env:OPENRIDE_SIGN_STORE_PASS","--key-pass","env:OPENRIDE_SIGN_KEY_PASS",
                   "--v1-signing-enabled","false","--v2-signing-enabled","true",
                   "--v3-signing-enabled","true","--v4-signing-enabled","false",
                   "--out",str(output),str(source)],env=environment,check=True)
    environment.pop("OPENRIDE_SIGN_STORE_PASS")
    environment.pop("OPENRIDE_SIGN_KEY_PASS")
    subprocess.run(tool + ["verify","--verbose",str(output)],env=environment,check=True)
    print("Signed APK:",output)


if __name__ == "__main__":
    main()
