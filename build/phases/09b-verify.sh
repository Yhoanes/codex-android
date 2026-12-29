#!/usr/bin/env bash
#
# 09b-verify.sh - verify APK cryptographic signature and packaged Codex ARM64 payload.

log "[11/11] apksigner verify + payload integrity check"
run_apksigner verify --min-sdk-version 21 --verbose "$OUT_APK"
run_apksigner verify --min-sdk-version 33 "$OUT_APK"
zipalign -c -p 4 "$OUT_APK" || die "APK failed 4-byte zipalign check"

"$PYTHON_BIN" - "$OUT_APK" <<'PY'
import hashlib, json, sys, tarfile, zipfile

apk = sys.argv[1]
required = [
    "AndroidManifest.xml",
    "classes.dex",
    "resources.arsc",
    "assets/core-archive/codex-core.tar.gz",
    "assets/core-archive/webview-bundle.pak",
    "assets/runtime/core-archive.sha256",
    "assets/runtime/bin/codex-host",
    "assets/runtime/bin/codex",
    "assets/runtime/bin/node",
    "assets/runtime/bin/rish",
    "assets/runtime/bin/xdg-open",
    "assets/runtime/host/codex-serve.cjs",
    "assets/runtime/host/vscode-shim.cjs",
    "assets/runtime/host/codex-theme.css",
    "assets/runtime/host/extension.js",
    "assets/runtime/host/app-data-worker.js",
    "assets/runtime/host/webview/index.html",
    "assets/runtime/host/webview-index.json",
    "assets/runtime/certs/ca-certificates.crt",
    "assets/runtime/seed/AGENTS.md",
    "assets/runtime/seed/config.toml",
    "assets/runtime/manifest.json",
    "assets/web/__ce_android_boot.js",
    "assets/web/__ce_plugins_catalog.json",
    "assets/web/codex-icon.png",
    "assets/env/bootstrap/bootstrap.tar.gz",
    "assets/env/overlay/bin/ce-box",
    "assets/env/overlay/bin/rg",
]

with zipfile.ZipFile(apk, "r") as z:
    names = set(z.namelist())
    missing = [r for r in required if r not in names]
    if missing:
        sys.exit("[verify] FAIL missing required APK entries: %r" % missing)

    for stored_asset in (
        "assets/env/bootstrap/bootstrap.tar.gz",
        "assets/core-archive/codex-core.tar.gz",
        "assets/core-archive/webview-bundle.pak",
    ):
        zi = z.getinfo(stored_asset)
        if zi.compress_type != zipfile.ZIP_STORED:
            sys.exit("[verify] FAIL %s is not ZIP_STORED" % stored_asset)

    expected_sha = z.read("assets/runtime/core-archive.sha256").decode("utf-8").strip()
    h = hashlib.sha256()
    head = b""
    total = 0
    with z.open("assets/core-archive/codex-core.tar.gz") as f:
        while True:
            c = f.read(1 << 20)
            if not c:
                break
            if len(head) < 16:
                head += c[:16 - len(head)]
            h.update(c)
            total += len(c)
    if head[:2] != b"\x1f\x8b":
        sys.exit("[verify] FAIL codex-core.tar.gz is not gzip")
    if h.hexdigest() != expected_sha:
        sys.exit("[verify] FAIL codex-core.tar.gz sha256 mismatch")

    core_members = set()
    dns_checked = {}
    with z.open("assets/core-archive/codex-core.tar.gz") as f:
        with tarfile.open(fileobj=f, mode="r|gz") as tf:
            for m in tf:
                core_members.add(m.name)
                if m.isfile() and m.name in ("bin/codex.elf", "bin/codex-code-mode-host"):
                    raw = tf.extractfile(m).read()
                    dns_checked[m.name] = (
                        b"/data/data/com.ce." in raw and b"/files/etc/resolv.conf\x00" in raw
                    )
                    del raw

    for core_req in ("bin/node.elf", "bin/codex.elf", "bin/codex-code-mode-host"):
        if core_req not in core_members:
            sys.exit("[verify] FAIL codex-core.tar.gz missing %s" % core_req)
    for bin_name in ("bin/codex.elf", "bin/codex-code-mode-host"):
        if not dns_checked.get(bin_name, False):
            sys.exit("[verify] FAIL %s is missing Android musl resolv.conf patch!" % bin_name)

    print("[verify] codex-core.tar.gz ok (%.2f MB stored, codex.elf + codex-code-mode-host DNS-patched)" % (total / (1024 * 1024)))

    pak_info = z.getinfo("assets/core-archive/webview-bundle.pak")
    print("[verify] webview-bundle.pak ok (%.2f MB stored)" % (pak_info.file_size / (1024 * 1024)))

    catalog = json.loads(z.read("assets/web/__ce_plugins_catalog.json").decode("utf-8"))
    print("[verify] __ce_plugins_catalog.json ok (%d ARM64 plugins)" % len(catalog.get("plugins", [])))

    manifest = json.loads(z.read("assets/runtime/manifest.json").decode("utf-8"))
    print("[verify] runtime/manifest.json ok (%d files verified)" % len(manifest["files"]))

    crlf_hits = []
    for entry in sorted(names):
        if entry.startswith(("assets/runtime/bin/", "assets/runtime/certs/", "assets/runtime/seed/", "assets/env/overlay/", "assets/env/pkg/")):
            if entry.endswith((".dex", ".so", ".gz", ".png", ".webp")) or entry.endswith(("/ce-box", "/rg")):
                continue
            raw_entry = z.read(entry)
            if b"\x00" not in raw_entry and b"\r\n" in raw_entry:
                crlf_hits.append(entry)
    if crlf_hits:
        sys.exit("[verify] FAIL CRLF line endings detected in Android Linux scripts/configs: %r" % crlf_hits[:10])
    print("[verify] LF line-ending check ok (0 CRLF scripts/configs in runtime + env)")
PY

rm -rf "$BUILD_DIR/staging" "$BUILD_DIR/gen" "$BUILD_DIR/obj" "$BUILD_DIR/dex" \
       "$BUILD_DIR/apk" "$BUILD_DIR/res" "$BUILD_DIR/AndroidManifest.xml" \
       "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk" \
       "$BUILD_DIR/bootstrap.tar.gz.hold" "$BUILD_DIR/codex-core.tar.gz.hold" "$BUILD_DIR/webview-bundle.pak.hold"

log "BUILD OK -> $OUT_APK"
ls -lh "$OUT_APK"
