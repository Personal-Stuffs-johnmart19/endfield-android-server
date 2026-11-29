"""Create an Android import ZIP from an existing Endfield runtime's assets."""

import argparse
import os
from pathlib import Path
from tempfile import NamedTemporaryFile
from zipfile import ZIP_DEFLATED, ZipFile


def make_archive(runtime: Path, output: Path) -> None:
    assets = runtime / "assets"
    if not (assets / "database" / "catalog.json").is_file():
        raise ValueError(f"Missing runtime catalog under {assets}")
    if not (assets / "configs" / "LocalServerPolicy.json").is_file():
        raise ValueError(f"Missing local server policy under {assets}")
    if output.is_relative_to(assets):
        raise ValueError("Place the ZIP outside the assets directory")
    if assets.is_symlink() or assets.is_junction():
        raise ValueError(f"Asset root is a link: {assets}")

    output.parent.mkdir(parents=True, exist_ok=True)
    with NamedTemporaryFile(dir=output.parent, suffix=".tmp", delete=False) as work:
        temporary = Path(work.name)
    try:
        count = 0
        with ZipFile(temporary, "w", compression=ZIP_DEFLATED, compresslevel=3) as archive:
            for directory, subdirs, files in os.walk(assets, followlinks=False):
                # The server loads these two trees; desktop branding lives elsewhere.
                if Path(directory) == assets:
                    subdirs[:] = ["configs", "database"]
                    files = []
                for name in sorted(subdirs + files):
                    path = Path(directory) / name
                    if path.is_symlink() or path.is_junction():
                        raise ValueError(f"Asset path is a link: {path}")
                subdirs.sort()
                for name in sorted(files):
                    path = Path(directory) / name
                    if not path.is_file():
                        raise ValueError(f"Asset path is not a regular file: {path}")
                    archive.write(path, path.relative_to(runtime).as_posix())
                    count += 1
        temporary.replace(output)
        print(f"Archived {count:,} assets to {output} ({output.stat().st_size:,} bytes)")
    finally:
        temporary.unlink(missing_ok=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("runtime", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    try:
        make_archive(args.runtime.resolve(strict=True), args.output.resolve())
    except (OSError, ValueError) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
