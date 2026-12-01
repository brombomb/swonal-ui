"""Verify saved tile order and visibility. Open Swonal Tile Test, then run this with its adb serial."""

import argparse
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET


PACKAGE = "com.swonal.tilepreview"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", help="target serial from adb devices")
    parser.add_argument("--adb", default="adb", help="path to Android platform-tools adb")
    args = parser.parse_args()
    xml_path = "/data/local/tmp/swonal-preview-" + uuid.uuid4().hex + ".xml"

    def adb(*words):
        return subprocess.check_output([args.adb, "-s", args.serial, *words], timeout=45).decode("utf-8")

    def preview_focused():
        windows = adb("shell", "dumpsys", "window")
        return re.search(r"mCurrentFocus=[^\n]*\scom\.swonal\.tilepreview/", windows) is not None

    def require_preview():
        if not preview_focused():
            raise RuntimeError("Open Swonal Tile Test and return it to the foreground.")

    def nodes():
        require_preview()
        adb("shell", "uiautomator", "dump", xml_path)
        tree = ET.fromstring(adb("exec-out", "cat", xml_path))
        return [n for n in tree.iter("node") if n.get("package") == PACKAGE]

    def bounds(node):
        return tuple(map(int, re.findall(r"-?\d+", node.attrib["bounds"])))

    def tap(node):
        require_preview()
        left, top, right, bottom = bounds(node)
        adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def button(name):
        needle = name.casefold()
        return next(n for n in nodes() if needle in (
            n.get("text", "").casefold(), n.get("content-desc", "").casefold()
        ))

    def restart():
        require_preview()
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.TilePreviewActivity")
        deadline = time.monotonic() + 10
        while not preview_focused():
            if time.monotonic() >= deadline:
                raise RuntimeError("Swonal Tile Test did not regain focus after restart.")
            time.sleep(0.15)

    def open_editor():
        # The fixed Edit tiles control also works with a hidden or scrolled-off status bar.
        tap(button("Edit tiles"))
        return [n for n in nodes() if n.get("checkable") == "true"]

    def names(rows):
        return [n.attrib["text"] for n in rows[:2]]

    require_preview()
    try:
        restart()
        rows = open_editor()
        first, second = names(rows)
        checked = rows[0].attrib["checked"]
        try:
            tap(rows[0])
            tap(button("Arrange tiles"))
            tap(button("Move " + first + " down"))
            tap(button("Done"))
            restart()
            if checked == "true":
                layout = nodes()
                restore = next(n for n in layout if n.get("content-desc") == "Restore " + first)
                workout = next(n for n in layout if n.get("resource-id", "").endswith(":id/mainColumn"))
                left, _, right, _ = bounds(restore)
                if not (0 <= left < right <= bounds(workout)[0]):
                    raise AssertionError("The hidden tile's restore button overlaps the workout column.")
            saved = open_editor()
            if names(saved) != [second, first] or saved[1].attrib["checked"] == checked:
                raise AssertionError("Tile order or visibility did not persist after reopening the preview.")
        finally:
            # Undo only the two test changes, including when an assertion fails partway.
            restart()
            rows = open_editor()
            tested = next(n for n in rows if n.get("text") == first)
            if tested.attrib["checked"] != checked:
                tap(tested)
            if names(rows) == [second, first]:
                tap(button("Arrange tiles"))
                tap(button("Move " + first + " up"))
            tap(button("Done"))
            restored = open_editor()
            try:
                if names(restored) != [first, second] or restored[0].attrib["checked"] != checked:
                    raise AssertionError("Could not restore the original preview selections.")
            finally:
                tap(button("Done"))
    finally:
        adb("shell", "rm", "-f", xml_path)
    print("Saved order and visibility survived reopening. Restored the original preview selections.")


if __name__ == "__main__":
    main()
