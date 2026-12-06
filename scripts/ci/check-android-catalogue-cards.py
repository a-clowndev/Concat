#!/usr/bin/env python3
"""Ensure Android ships the original renderer cards for every built-in visual package."""
import argparse
from pathlib import Path
import tomllib
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
PACKAGES = ROOT / "src/crates/concat-effects/packages"
CARDS = ROOT / "src/crates/concat/cards"


def check(apk: Path | None) -> None:
    visual = {}
    for manifest in PACKAGES.glob("*/effect.toml"):
        info = tomllib.loads(manifest.read_text(encoding="utf-8"))["effect"]
        if info["kind"] in {"effect", "filter", "transition"}:
            visual[info["id"]] = info["kind"]
    if not visual:
        raise ValueError("No built-in visual packages found")

    cards = {card.stem: card for card in CARDS.glob("*.jpg")}
    missing = sorted(set(visual) - set(cards))
    if missing:
        raise ValueError(f"Visual packages without rendered artwork: {missing}")

    for ident in visual:
        data = cards[ident].read_bytes()
        if not data.startswith(b"\xff\xd8") or not data.endswith(b"\xff\xd9"):
            raise ValueError(f"Invalid JPEG markers: {ident}")

    if apk is not None:
        with ZipFile(apk) as archive:
            for ident in visual:
                name = f"assets/{ident}.jpg"
                if archive.namelist().count(name) != 1:
                    raise ValueError(f"Missing or duplicate APK artwork: {name}")
                if archive.read(name) != cards[ident].read_bytes():
                    raise ValueError(f"APK artwork differs from source: {name}")

    summary = ", ".join(f"{sum(k == kind for k in visual.values())} {kind}" for kind in sorted(set(visual.values())))
    print(f"Verified {len(visual)} original cards ({summary})" + (f" in {apk}" if apk else " in source"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, help="Validate packaged artwork, byte-for-byte against the rendered source")
    check(parser.parse_args().apk)
