#!/usr/bin/env python3
"""On-device local profile & unsigned build-kit generator for Peanuts Native.

Runs inside the :pack process's embedded CPython 3.14 (PackEngine / PackNative).
Usage:
  profile_builder.py <direct_dir> <out_kit_zip> <title_id_upper> <game_name> <version_dec> <prod_keys> [status_tsv]
"""
import collections
import hashlib
import os
import re
import runpy
import shutil
import struct
import sys
import time
import traceback
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent   # peanuts/tools -> peanuts -> repo root


def write_status(status_path: Path | None, stage: str, pct: int, msg: str, extra: str = ""):
    print(f"[STAGE] {stage}:{pct}:{msg}", flush=True)
    if not status_path:
        return
    try:
        status_path.parent.mkdir(parents=True, exist_ok=True)
        tmp = status_path.with_suffix(".tmp")
        clean_msg = msg.replace("\t", " ").replace("\n", " ")
        clean_extra = extra.replace("\t", " ").replace("\n", " ")
        tmp.write_text(f"{stage}\t{pct}\t{clean_msg}\t{clean_extra}\n", encoding="utf-8")
        tmp.replace(status_path)
    except OSError:
        pass


def extract_nup_exefs(nup_path: Path, ver_dec: int, out_dir: Path) -> tuple[Path, str, str, str, int]:
    """Extracts only exefs/ (and control.nacp if present) from a .nup without copying RomFS."""
    import nup as _nup
    n = _nup.Nup(str(nup_path))
    pkg = None
    if ver_dec > 0:
        for p in n.packages:
            if p.kind == _nup.UPDATE and p.version == ver_dec:
                pkg = p
                break
    if pkg is None:
        pkg = n.default()
    if pkg.exefs == _nup.NONE:
        raise FileNotFoundError(f"No exefs inside {nup_path}:{pkg.selector()}")
    exefs_dir = out_dir / "exefs"
    shutil.rmtree(out_dir, ignore_errors=True)
    exefs_dir.mkdir(parents=True, exist_ok=True)
    for name, node in n.children(pkg.exefs):
        if not n.is_dir(node):
            (exefs_dir / name).write_bytes(n.read(node))
    # Optional control.nacp for display version
    nacp_node = n.lookup(('pkg', pkg.index), 'control.nacp')
    if nacp_node is not None and not n.is_dir(nacp_node):
        (out_dir / "control.nacp").write_bytes(n.read(nacp_node))
    disp = read_display_version(out_dir, "?")
    tid_hex = f"{pkg.title_id:016X}"
    if pkg.kind == _nup.UPDATE:
        tid_hex = f"{(pkg.title_id & ~0xFFF):016X}"
    romfs_spec = f"{nup_path}:{pkg.selector()}/romfs"
    return exefs_dir, romfs_spec, disp, tid_hex, int(pkg.version)


def find_ver_dir(direct_dir: Path, ver_dec: int) -> Path:
    if ver_dec > 0:
        cand = direct_dir / "updates" / str(ver_dec)
        if (cand / "exefs").is_dir():
            return cand
    cand = direct_dir / "base"
    if (cand / "exefs").is_dir():
        return cand
    upds = sorted((direct_dir / "updates").glob("*")) if (direct_dir / "updates").is_dir() else []
    for u in reversed(upds):
        if (u / "exefs").is_dir():
            return u
    raise FileNotFoundError(f"No exefs folder found in {direct_dir}")


def read_display_version(ver_dir: Path, fallback: str) -> str:
    nacp = ver_dir / "control.nacp"
    if nacp.is_file():
        data = nacp.read_bytes()
        if len(data) >= 0x3070:
            raw = data[0x3060:0x3070].split(b"\x00", 1)[0].decode("utf-8", errors="ignore").strip()
            if raw and re.match(r"^\d+(\.\d+)+$", raw):
                return raw
            if raw:
                return raw
    return fallback


def sanitize_zip_store(val: str) -> str:
    return ":".join(p for p in val.split(":") if p and p != ".metallib")


def pick_romfs_marker(romfs_spec: str) -> str:
    import romfs as rfs
    best = ("", -1)
    try:
        for d, _, names in rfs.os.walk(romfs_spec):
            for n in names:
                p = os.path.join(d, n)
                try:
                    sz = rfs.os.stat(p).st_size
                except OSError:
                    continue
                if 1024 <= sz <= 200 * 1024 * 1024 and sz > best[1]:
                    rel = os.path.relpath(p, romfs_spec).replace("\\", "/")
                    best = (rel, sz)
            if best[1] > 1024 * 1024:
                break
    except Exception:
        pass
    return best[0]


def infer_shader_groups(map_path: Path) -> str:
    if not map_path.is_file():
        return ""
    counts = collections.Counter()
    for line in map_path.read_text(encoding="utf-8", errors="replace").splitlines():
        if not line or line.startswith("#") or line.startswith("package\t"):
            continue
        cols = line.split("\t")
        if len(cols) >= 3 and cols[2].startswith("/"):
            top = cols[2].split("/", 2)[1]
            if top:
                counts[top] += 1
    if not counts:
        return ""
    return " ".join(f"/{f}/={re.sub(r'[^a-z0-9]+', '', f.lower()) or 'shaders'}" for f, _ in counts.most_common(12))


def write_game_tsv(out_path: Path, title_id: str, game_name: str, ver_dec: int, disp_ver: str,
                   facts: dict, guesses: dict, romfs_marker: str, shader_groups: str) -> str:
    mods_info = facts["mods"]
    mod_list = guesses.get("modules", ("main sdk", ""))[0].split()
    build_parts = [f"{m}={mods_info[m]['bid']}" for m in mod_list if m in mods_info]
    if not build_parts:
        build_parts = [f"{m}={info['bid']}" for m, info in mods_info.items()]

    # Kits.unsignedInfo enforces program_id == title_id
    lines = [
        f"# Local profile generated on-device for {game_name}",
        f"# SDK: {facts.get('sdk', '?')}, system resource: {facts.get('sysres', 0) // (1 << 20)} MB",
        "title_id\t" + title_id,
        "program_id\t" + title_id,
        "name\t" + game_name.replace("\t", " ").replace("\n", " "),
        f"build\tv{ver_dec}\t{disp_ver}\t" + "\t".join(build_parts),
        f"package\tv{ver_dec}",
        f"shader_versions\tv{ver_dec}",
        "modules\t" + " ".join(mod_list),
    ]
    if romfs_marker:
        lines.append("romfs_marker\t" + romfs_marker)
    if "zip_store" in guesses:
        zs = sanitize_zip_store(guesses["zip_store"][0])
        if zs:
            lines.append("zip_store\t" + zs)

    for k in ("mem_reserve", "mem_alias", "mem_stack", "mem_used", "app_pool", "address_space", "sys_resource", "op_mode", "pad_layout"):
        if k in guesses:
            val, why = guesses[k]
            if why:
                lines.append(f"# guess: {why}")
            lines.append(f"{k}\t{val}")
    if "sys_resource" not in guesses and facts.get("sysres", 0):
        lines.append(f"sys_resource\t{facts['sysres']:#x}")

    if shader_groups:
        lines.append("shader_groups\t" + shader_groups)
    # Unlock experimental opt-in 60/90/120 fps present pacing (safe 60 fps default, Game owned selectable)
    lines.append("fps_limit_present\t1")
    lines.append("fps_limit_max\t120")
    lines.append(f"shader_note\t{game_name} shaders")
    lines.append("")
    out_path.write_text("\n".join(lines), encoding="utf-8", newline="\n")

    # Build the matching builds string for Profile.parse() (NX_PROFILES column 4)
    ver_num = str(ver_dec)
    at_ver = f" @{disp_ver}" if re.match(r"^\d+(\.\d+)+$", disp_ver) else ""
    return f"{ver_num}{at_ver} " + " ".join(build_parts)


def make_index_row(title_id: str, game_name: str, shader_total: int, shader_inputs: str, builds_col: str) -> str:
    """Builds the exact 57-column NX_PROFILES row expected by Profile.parse() and Kits.unsignedInfo()."""
    cols = [""] * 57
    safe_name = game_name.replace("\t", " ").replace("\n", " ").replace('"', " ")
    cols[0] = title_id
    cols[1] = safe_name
    cols[2] = str(shader_total)
    cols[3] = shader_inputs
    cols[4] = builds_col
    cols[5] = ""            # reqs
    cols[6] = "bring-up"    # status
    cols[11] = "segment"    # gpuTs default
    cols[17] = "1"          # presentOnly (experimental opt-in frame rate cap, defaults to 60)
    cols[31] = "120"        # fpsLimitMax (unlocks 60 / 90 / 120 fps choices)
    cols[34] = "20"         # fpsLimitMin
    # Columns 20, 33, 36, 39, 48 (code), 49, 55 MUST stay empty for unsigned kits!
    return "\t".join(cols)


def compute_shader_inputs(title_id: str) -> str:
    try:
        import subprocess
        # dmsh_chain.py lives in dm/gfx/tools; call its inputs function directly in-process
        sys.path.insert(0, str(REPO / "dm/gfx/tools"))
        import dmsh_chain
        if hasattr(dmsh_chain, "inputs_digest"):
            d = dmsh_chain.inputs_digest()
            if isinstance(d, str) and re.fullmatch(r"[0-9a-f]{12}", d):
                return d
    except Exception:
        pass
    return "unknown"


def main() -> int:
    if len(sys.argv) < 7:
        print("[RED] usage: profile_builder.py <direct_dir> <out_kit_zip> <title_id> <name> <version_dec> <prod_keys> [status_tsv]", flush=True)
        return 2

    t0 = time.time()
    direct_dir = Path(sys.argv[1]).resolve()
    out_zip = Path(sys.argv[2]).resolve()
    title_id = sys.argv[3].strip().upper()
    game_name = sys.argv[4].strip() or title_id
    ver_dec = int(sys.argv[5])
    prod_keys = sys.argv[6]
    status_path = Path(sys.argv[7]) if len(sys.argv) >= 8 and sys.argv[7] else None

    os.environ["DM_NX_KEYS"] = prod_keys
    for rel in ("dm/peanuts", "dm/tools", "dm/games", "dm/gfx/tools", "dm/peanuts/profile"):
        p = str(REPO / rel)
        if p not in sys.path:
            sys.path.insert(0, p)

    is_nup = direct_dir.is_file() and direct_dir.suffix.lower() == ".nup"
    if is_nup:
        work_dir = out_zip.parent / f"work_{title_id}" / "profile_work"
        nup_meta_dir = work_dir / "nup_meta"
        write_status(status_path, "exefs", 10, "Reading ExeFS from .nup (zero RomFS copy)...")
        exefs_dir, romfs_spec, disp_ver, nup_tid, nup_ver = extract_nup_exefs(direct_dir, ver_dec, nup_meta_dir)
        if not re.fullmatch(r"[0-9A-F]{16}", title_id):
            title_id = nup_tid
        if ver_dec <= 0 and nup_ver > 0:
            ver_dec = nup_ver
        print(f"[INFO] NUP source={direct_dir} pkg={romfs_spec} tid={title_id} ver={ver_dec} ({disp_ver})", flush=True)
    else:
        ver_dir = find_ver_dir(direct_dir, ver_dec)
        exefs_dir = ver_dir / "exefs"
        manifest = direct_dir / "nsp-direct.tsv"
        if not manifest.is_file():
            write_status(status_path, "error", 0, f"Manifest missing: {manifest}")
            return 1
        disp_ver = read_display_version(ver_dir, "?")
        romfs_spec = f"{manifest}:romfs"
        work_dir = direct_dir.parent / "profile_work"

    override_exefs = os.environ.get("DM_OVERRIDE_EXEFS_DIR", "").strip()
    if override_exefs:
        cand = Path(override_exefs).resolve()
        if (cand / "main").is_file() and (cand / "main.npdm").is_file():
            exefs_dir = cand
            print(f"[INFO] Using external exefs override: {exefs_dir}", flush=True)
        else:
            write_status(status_path, "error", 0, f"External exefs folder missing main/main.npdm: {cand}")
            return 1

    write_status(status_path, "survey", 18, "Checking ARM64 and reading ExeFS...")
    import profile_guess as pg
    if override_exefs and not re.fullmatch(r"[0-9A-F]{16}", title_id):
        _, npdm_pid = pg.npdm(exefs_dir / "main.npdm")
        if npdm_pid:
            title_id = f"{npdm_pid:016X}"
    if not pg.aarch64(exefs_dir / "main.npdm"):
        write_status(status_path, "error", 0, "32-bit (ARM32) game: unsupported (ARM64 required).")
        return 3

    write_status(status_path, "survey", 28, "Analyzing engine, SDK and memory layout...")
    facts = pg.facts_of(str(exefs_dir), romfs_spec)
    guesses = pg.guess(facts)
    romfs_marker = pick_romfs_marker(romfs_spec)
    print(f"[INFO] SDK={facts.get('sdk', '?')} sysres={facts.get('sysres', 0) // (1 << 20)}MB modules={guesses.get('modules', ('?', ''))[0]}", flush=True)

    games_root = work_dir / "games"
    prof_dir = games_root / title_id
    pkg_dir = work_dir / "split_pkg"
    shutil.rmtree(prof_dir, ignore_errors=True)
    shutil.rmtree(pkg_dir, ignore_errors=True)
    prof_dir.mkdir(parents=True, exist_ok=True)
    pkg_dir.mkdir(parents=True, exist_ok=True)

    game_tsv = prof_dir / "game.tsv"
    builds_col = write_game_tsv(game_tsv, title_id, game_name, ver_dec, disp_ver, facts, guesses, romfs_marker, "")

    write_status(status_path, "shaders", 40, "Scanning shaders (shader_split.py)...")
    map_out = prof_dir / "shader_map.tsv"
    facts_out = prof_dir / "shader_facts.tsv"
    pairs_out = prof_dir / "shader_pairs.tsv"
    pso_out = prof_dir / "pso_pairs.tsv"
    files_out = prof_dir / "shader_files.tsv"
    split_script = str(REPO / "dm/gfx/tools/shader_split.py")

    old_argv, old_env = list(sys.argv), dict(os.environ)
    try:
        os.environ["DM_GAMES_DIR"] = str(games_root)
        os.environ["DM_GAME"] = title_id
        os.environ["DM_SPLIT_FILES"] = str(files_out)
        os.environ["DM_NX_KEYS"] = prod_keys
        # Match PackService.java: enable nxpack_worker so shader_split.py can run without fork()
        worker = REPO.parent / "python" / "bin" / "nxpack_worker"
        if worker.is_file():
            os.environ["DM_SPLIT_WORKER"] = f"/system/bin/linker64 {worker}"
            print(f"[INFO] DM_SPLIT_WORKER={os.environ['DM_SPLIT_WORKER']}", flush=True)
        sys.argv = [
            split_script,
            romfs_spec,
            str(exefs_dir / "main"),
            str(pkg_dir),
            str(map_out),
            str(facts_out),
            str(pairs_out),
            str(pso_out),
        ]
        runpy.run_path(split_script, run_name="__main__")
    except SystemExit as e:
        code = e.code if isinstance(e.code, int) else (0 if e.code is None else 1)
        if code != 0:
            print(f"[RED] shader_split.py exited {code}: {e.code}", flush=True)
            write_status(status_path, "error", 0, f"shader_split.py failed (exit {code}): {e.code}")
            return 4
    except Exception as e:
        traceback.print_exc()
        print(f"[RED] shader_split.py error: {e}", flush=True)
        write_status(status_path, "error", 0, f"shader_split.py error: {type(e).__name__}: {e}")
        return 4
    finally:
        sys.argv = old_argv
        os.environ.clear()
        os.environ.update(old_env)

    # Count extracted shaders — refuse to emit an empty shader_map.tsv that breaks Prepare
    n_shaders = 0
    if map_out.is_file():
        for line in map_out.read_text(encoding="utf-8", errors="replace").splitlines():
            if line and not line.startswith("#") and not line.startswith("package\t"):
                n_shaders += 1
    if n_shaders == 0:
        msg = "shader_split.py found 0 shaders — check log for details (unsupported archive or runtime GLSLC)."
        print(f"[RED] {msg}", flush=True)
        write_status(status_path, "error", 0, msg)
        return 5
    for p, hdr in (
        (facts_out, "# shader_facts\n"),
        (pairs_out, "# vertex\tpixel\n"),
        (pso_out, "# vertex\tpixel\n"),
    ):
        if not p.is_file():
            p.write_text(hdr, encoding="utf-8", newline="\n")

    shader_groups = infer_shader_groups(map_out)
    builds_col = write_game_tsv(game_tsv, title_id, game_name, ver_dec, disp_ver, facts, guesses, romfs_marker, shader_groups)

    write_status(status_path, "profile", 82, f"Compiling runtime profile.bin ({n_shaders} shaders)...")
    profile_bin = work_dir / f"{title_id}.profile.bin"
    os.environ["DM_GAMES_DIR"] = str(games_root)
    import gen_runtime_profile as grp
    import game as gamepy
    # Reload game module search path via DM_GAMES_DIR
    g = gamepy.load(title_id)
    profile_bin.write_bytes(grp.build_profile_bytes(g))

    shader_inputs = compute_shader_inputs(title_id)
    index_row = make_index_row(title_id, game_name, n_shaders, shader_inputs, builds_col)

    write_status(status_path, "kit", 92, "Packaging unsigned build kit...")
    # Write kit.tsv matching Kits.unsignedInfo() (strictly NO .py files inside the zip!)
    kit_lines = [
        "format\t1",
        f"title_id\t{title_id}",
        f"version\tlocal-v{ver_dec}",
        f"source\tEvergreen Forge local profile builder",
        f"index\t{index_row}",
    ]
    out_zip.parent.mkdir(parents=True, exist_ok=True)
    tmp_zip = out_zip.with_suffix(".zip.part")
    with zipfile.ZipFile(tmp_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("kit.tsv", "\n".join(kit_lines) + "\n")
        for f in sorted(prof_dir.iterdir()):
            if f.is_file() and f.suffix != ".py" and f.suffix != ".pyc":
                zf.write(f, f"dm/games/{title_id}/{f.name}")
        zf.write(profile_bin, f"profiles/{title_id}.profile.bin")
        # Empty seed & programs placeholders so GenericProfile finds them cleanly
        zf.writestr(f"profiles/{title_id}.seed", b"")
        zf.writestr(f"profiles/{title_id}.programs", b"")
    tmp_zip.replace(out_zip)

    shutil.rmtree(pkg_dir, ignore_errors=True)
    elapsed = time.time() - t0
    write_status(status_path, "done", 100, f"Ready in {elapsed:.1f} s ({n_shaders} shaders)", f"{n_shaders}|{disp_ver}|{facts.get('sdk', '?')}|{out_zip}")
    print(f"[RESULT] {n_shaders}|{disp_ver}|{facts.get('sdk', '?')}|{out_zip}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
