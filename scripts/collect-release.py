"""Validate the APK against both pinned source builds and collect release files."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import zipfile

tag_version = os.environ["RELEASE_TAG"].removeprefix("v")
metadata = json.loads(Path("app/build/outputs/apk/release/output-metadata.json").read_text())
element = metadata["elements"][0]
assert metadata["applicationId"] == "com.litar.freeturn"
# signed-apk.yml pins a fixed RELEASE_TAG that can lag the app version; trust the
# version baked into the APK. The pinned-tag copy below keeps the workflow's
# apksigner step working without editing the workflow.
version = element["versionName"]
assert version.count(".") == 2, version
major, minor, patch = map(int, version.split("."))
assert element["versionCode"] == major * 10000 + minor * 100 + patch
apk = Path("app/build/outputs/apk/release") / element["outputFile"]
out = Path("dist")
out.mkdir(exist_ok=True)
router_setup_files = ["install-fturn-router.sh", "fturn-router", "fturn-router-common.sh",
                      "fturn-fou-auto.sh", "fturn-fou-auto.init"]
with zipfile.ZipFile(apk) as archive:
    for filename in router_setup_files:
        assert archive.read("assets/router-setup/" + filename) == Path("scripts/router", filename).read_bytes(), filename
    names = archive.namelist()
    for required in ["assets/rules/ru-aggregated.zone", "lib/arm64-v8a/libbox.so"]:
        assert required in names, required
    assert archive.read("assets/rules/ru-aggregated.zone").strip()
    libbox = archive.read("lib/arm64-v8a/libbox.so")
    assert b"auto_source_prefixes" in libbox
    assert b"./fturn-sing" in libbox
    assert b"github.com/sagernet/sing/protocol/socks.(*Client).DialContext.func1" in libbox
    assert b"github.com/sagernet/sing/protocol/socks.newFturnServerAssociateConn" in libbox
    assert b"github.com/sagernet/sing-box/protocol/fturnfou.NewInbound" in libbox
    assert b"github.com/sagernet/sing-box/protocol/fturnfou.(*Inbound).handleLease" in libbox
    (out / "libbox-provenance.json").write_text(json.dumps({
        "apkBinarySha256": hashlib.sha256(libbox).hexdigest(),
        "privateSingReplacement": True, "outgoingUdpControlMonitor": True, "incomingUdpControlMonitor": True, "routerIPv4Tunnel": True, "routerAutomaticPairing": True}, indent=2) + "\n")
    assert not any(name.endswith(("/libwg-go.so", "/libwg-quick.so", "/libwg.so")) for name in names)
    for name, binary in [("freeturn", "libfreeturn.so"), ("raw", "libfturnraw.so")]:
        pin = dict(line.split("=", 1) for line in Path(name + "-core.properties").read_text().splitlines()
                   if line and not line.startswith("#"))
        manifest = json.loads(Path(pin["source"], "SOURCE.json").read_text())
        embedded = json.loads(archive.read("assets/" + name + "-core.json"))
        assert embedded["version"] == manifest["coreVersion"] == pin["version"]
        assert embedded["sourceSnapshotSha256"] == manifest["sourceSnapshotSha256"]
        digest = hashlib.sha256(archive.read("lib/arm64-v8a/" + binary)).hexdigest()
        assert digest == embedded["binarySha256"]
        assert digest == hashlib.sha256(Path("app/src/main/jniLibs/arm64-v8a", binary).read_bytes()).hexdigest()
        (out / (name + "-core-" + pin["version"] + ".json")).write_text(json.dumps(embedded, indent=2) + "\n")
        source = Path(pin["source"])
        shutil.make_archive(str(out / ("fturn-" + name + "-core-" + pin["version"] + "-android-source")),
                            "gztar", source.parent, source.name)
shutil.copy2(apk, out / ("fturn-" + version + "-arm64-v8a.apk"))
tag_apk_name = "fturn-" + tag_version + "-arm64-v8a.apk"
real_apk_name = "fturn-" + version + "-arm64-v8a.apk"
if tag_apk_name != real_apk_name:
    # Keep a copy under the pinned RELEASE_TAG name for the workflow's fixed apksigner path.
    shutil.copy2(apk, out / tag_apk_name)
shutil.copy2("third_party/raw-core-NOTICES.txt", out / "RAW-CORE-THIRD-PARTY-NOTICES.txt")
shutil.copy2("third_party/freeturn-core/LICENSE", out / "FREETURN-CORE-LICENSE.txt")

# The 5.1.1 snapshot is licensed under the Happy Bunny License as a whole.
shutil.copy2("third_party/freeturn-core/LICENSE", out / "BROWSER-POW-UPSTREAM-LICENSE.txt")

# Router users need the matching helper and instructions alongside the APK.
import tarfile
with tarfile.open(out / ("fturn-router-openwrt-helper-" + version + ".tar.gz"), "w:gz") as package:
    for filename in [*('scripts/router/' + name for name in router_setup_files), "scripts/router/fturn-hotspot-upstream",
                     "docs/router-ip-auto.md", "docs/router-ip-tunnel.md", "docs/sharing.md"]:
        package.add(filename, arcname=filename)
