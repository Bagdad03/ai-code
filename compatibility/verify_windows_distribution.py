"""Check the contents of the GitHub and Marketplace Windows plugin archives."""

import argparse
from io import BytesIO
from pathlib import Path
import re
from xml.etree import ElementTree
from zipfile import ZipFile


def verify(path: Path, *, marketplace: bool) -> str:
    with ZipFile(path) as archive:
        entries = archive.namelist()
        for required in ("system-codex-only", "LICENSE", "NOTICE", "PRIVACY.md"):
            assert any(name.endswith("/" + required) for name in entries), (path, required)
        assert not any("/native/" in name for name in entries), path

        classes = set()
        descriptors = []
        for name in entries:
            if not name.endswith(".jar"):
                continue
            with ZipFile(BytesIO(archive.read(name))) as library:
                members = library.namelist()
                classes.update(member for member in members if member.endswith(".class"))
                if "META-INF/plugin.xml" in members:
                    descriptor = ElementTree.fromstring(library.read("META-INF/plugin.xml"))
                    if descriptor.findtext("id") == "dev.codexreview.cli":
                        descriptors.append(descriptor)

    assert len(descriptors) == 1, (path, "expected one AI Code descriptor")
    descriptor = descriptors[0]
    action = descriptor.find("./actions/action[@id='CodexReview.UpdateFromZip']")
    assert (action is not None) != marketplace, (path, "unexpected ZIP update action")
    for package, class_name in (("actions", "UpdateAiCodeAction"), ("update", "PluginUpdateCoordinator")):
        prefix = f"com/openai/codex/jetbrains/{package}/{class_name}"
        present = any(name == prefix + ".class" or name.startswith(prefix + "$") for name in classes)
        assert present != marketplace, (path, class_name)

    dependencies = {node.attrib["id"] for node in descriptor.findall("./dependencies/plugin")}
    assert {"com.intellij.modules.os.windows", "com.intellij.modules.arch.x86_64"} <= dependencies, path
    assert descriptor.find("idea-version").attrib == {"since-build": "262", "until-build": "263.*"}, path
    version = descriptor.findtext("version")
    pattern = r"\d+\.\d+\.\d+" if marketplace else r"\d+(?:\.\d+)+-windows-x86_64"
    assert version and re.fullmatch(pattern, version), (path, version)
    print(f"Verified {path} ({version})")
    return version


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("github_zip", type=Path)
    parser.add_argument("marketplace_zip", type=Path)
    args = parser.parse_args()
    verify(args.github_zip, marketplace=False)
    verify(args.marketplace_zip, marketplace=True)


if __name__ == "__main__":
    main()
