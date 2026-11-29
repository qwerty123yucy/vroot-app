#!/usr/bin/env python3
"""Copy clean UI/terminal modules from /root/termux-app into /root/vroot-app without bootstrap bloat."""
import os
import shutil

SRC = "/root/termux-app"
DST = "/root/vroot-app"

MODULES = ("terminal-emulator", "terminal-view", "termux-shared", "app")


def copy_tree_clean(src_dir: str, dst_dir: str, skip_rel=()):
    for root, dirs, files in os.walk(src_dir):
        rel_root = os.path.relpath(root, src_dir).replace(os.sep, "/")
        if rel_root == ".":
            rel_root = ""
        # Prune build dirs and skipped subtrees
        dirs[:] = [
            d for d in dirs
            if d not in ("build", ".cxx", ".externalNativeBuild")
            and (f"{rel_root}/{d}".lstrip("/") not in skip_rel)
        ]
        target_root = os.path.join(dst_dir, rel_root) if rel_root else dst_dir
        os.makedirs(target_root, exist_ok=True)
        for fn in files:
            if fn.endswith(".zip") and fn.startswith("bootstrap-"):
                continue
            src_f = os.path.join(root, fn)
            dst_f = os.path.join(target_root, fn)
            # Preserve rescue-rootfs.zip already generated in app/src/main/assets
            if os.path.abspath(dst_f) == os.path.abspath(f"{DST}/app/src/main/assets/rescue-rootfs.zip"):
                continue
            shutil.copy2(src_f, dst_f)


def main():
    for mod in MODULES:
        skip = ("src/main/cpp",) if mod == "app" else ()
        copy_tree_clean(f"{SRC}/{mod}", f"{DST}/{mod}", skip_rel=skip)
    for top_file in ("LICENSE.md", ".editorconfig"):
        if os.path.isfile(f"{SRC}/{top_file}"):
            shutil.copy2(f"{SRC}/{top_file}", f"{DST}/{top_file}")
    print("[ok] Scaffolded 4 modules into /root/vroot-app (without Termux bootstrap).")


if __name__ == "__main__":
    main()
