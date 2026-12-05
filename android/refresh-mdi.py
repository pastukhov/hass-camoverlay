#!/usr/bin/env python3
"""Regenerate the licensed MDI font and sorted lookup table from the pinned packages."""

import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import tarfile

from fontTools import subset
from fontTools.ttLib import TTFont


FONT_SHA256 = "66131558352dc8df724feac30f3b7bf7ee7311a79e4f8436f3637c0993edb773"
SVG_SHA256 = "de92e5dc9ce46c392ab5c53aa7190b19f82b40cb48872a083f788c7e13e91fef"
ALLOWED_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,62}\Z")


def package_file(path, digest, member):
  contents = path.read_bytes()
  if hashlib.sha256(contents).hexdigest() != digest:
    raise ValueError(f"{path} differs from the pinned MDI release")
  with tarfile.open(fileobj=io.BytesIO(contents), mode="r:gz") as archive:
    with archive.extractfile(member) as resource:
      return resource.read()


def names_and_glyphs(metadata):
  non_brand = [icon for icon in metadata if "Brand / Logo" not in icon["tags"]]
  all_canonical = {icon["name"] for icon in metadata}
  names = {icon["name"]: int(icon["codepoint"], 16) for icon in non_brand}
  aliases = {}
  for icon in non_brand:
    codepoint = names[icon["name"]]
    for alias in icon["aliases"]:
      if alias not in all_canonical:
        aliases.setdefault(alias, set()).add(codepoint)
  names.update({alias: next(iter(glyphs)) for alias, glyphs in aliases.items() if len(glyphs) == 1})
  if any(not ALLOWED_NAME.fullmatch(name) for name in names):
    raise ValueError("An upstream icon name cannot be represented in the MQTT schema")
  return names, {int(icon["codepoint"], 16) for icon in non_brand}


def main():
  parser = argparse.ArgumentParser(description=__doc__)
  parser.add_argument("font_package", type=Path)
  parser.add_argument("svg_package", type=Path)
  parser.add_argument("--assets", type=Path, default=Path(__file__).with_name("assets"))
  args = parser.parse_args()
  metadata = json.loads(package_file(args.svg_package, SVG_SHA256, "package/meta.json"))
  names, glyphs = names_and_glyphs(metadata)
  font_data = package_file(args.font_package, FONT_SHA256, "package/fonts/materialdesignicons-webfont.ttf")
  with TTFont(io.BytesIO(font_data), recalcTimestamp=False) as font:
    if not glyphs.issubset(font.getBestCmap()):
      raise ValueError("The MDI metadata contains glyphs absent from the source font")
    subsetting = subset.Subsetter()
    subsetting.populate(unicodes=glyphs)
    subsetting.subset(font)
    if set(font.getBestCmap()) != glyphs:
      raise ValueError("The generated font differs from the selected glyphs")
    font.save(args.assets / "mdi-overlay.ttf")
  catalog = "".join(f"{name}\t{codepoint:X}\n" for name, codepoint in sorted(names.items()))
  (args.assets / "mdi-icons.tsv").write_text(catalog, encoding="ascii", newline="\n")
  print(f"{len(glyphs)} non-brand glyphs and {len(names)} names")


if __name__ == "__main__":
  main()
