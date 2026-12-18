"""Writes fixtures/*.json and fixtures/expectations.json (see README.md). Run from anywhere:
python3 packages/theme-packs/make-fixtures.py, then regenerate results.json on the kiosk side."""
import json, os, sys
D = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixtures")
os.makedirs(D, exist_ok=True)
for f in os.listdir(D):
    if f.endswith('.json') and f not in ('expectations.json', 'results.json'):
        os.remove(os.path.join(D, f))
B = chr(92)
exp = []
def base(**over):
    d = {"format": "swonal-theme", "schemaVersion": 1, "id": "sunrise", "name": "Sunrise", "version": 1, "author": "Alex", "dark": {}}
    d.update(over)
    return d
def dump(obj, indent=2):
    return json.dumps(obj, indent=indent, ensure_ascii=False) + "\n"
def add(name, text, ok, reason=None, warnings=None, note=""):
    with open(os.path.join(D, name + ".json"), "w", encoding="utf-8", newline="") as fh:
        fh.write(text)
    e = {"file": name + ".json", "ok": ok}
    if reason is not None: e["reason"] = reason
    if ok: e["warnings"] = warnings or []
    if note: e["note"] = note
    exp.append(e)

FONT_W = "typography.family is not a font this app has, so Inter is used"
CORN_W = "shape.corners is not a corner style this app has, so standard corners are used"

# --- accepted
add("minimal", dump(base()), True, note="dark {} is Classic dark")
add("full", dump(base(id="slate-studio", name="Slate Studio", version=3, author="kudy",
    dark={"canvas": "#06090E", "surfaceSolid": "#F00C121E", "textMuted": "#9AA8BD"},
    light={"textPrimary": "#0B1220"},
    typography={"family": "atkinson-hyperlegible-next"}, shape={"corners": "round"})), True)
add("barlow-sharp-dark-only", dump(base(id="night-shift", typography={"family": "barlow"}, shape={"corners": "sharp"})), True)
add("no-author", dump({k: v for k, v in base().items() if k != "author"}), True)
add("author-null", dump(base(author=None)), True)
add("light-empty", dump(base(light={})), True, note="light {} means Classic light, and it is checked")
add("light-null", dump(base(light=None)), True)
add("unknown-font", dump(base(typography={"family": "comic-sans"})), True, warnings=[FONT_W])
add("unknown-corners", dump(base(shape={"corners": "squircle"})), True, warnings=[CORN_W])
add("unknown-font-and-corners", dump(base(shape={"corners": "blob"}, typography={"family": "papyrus"})), True,
    warnings=[FONT_W, CORN_W], note="font warning first whatever the key order")
add("font-uppercase-is-unknown", dump(base(typography={"family": "Inter"})), True, warnings=[FONT_W])
add("font-padded-is-unknown", dump(base(typography={"family": " inter"})), True, warnings=[FONT_W])
add("font-empty-is-unknown", dump(base(typography={"family": ""})), True, warnings=[FONT_W])
add("typography-null", dump(base(typography=None, shape=None)), True)
add("typography-empty", dump(base(typography={}, shape={})), True)
add("family-null", dump(base(typography={"family": None}, shape={"corners": None})), True)
add("unknown-keys-ignored", dump(base(motion={"speed": 2}, dark={"canvas": "#06090E", "glow": 5, "accentPrimary": "#FF0000"},
    typography={"family": "barlow", "size": 3}, shape={"corners": "round", "density": "compact"})), True,
    note="safety and accent keys are not pack keys, so they are ignored like any unknown key")
add("proto-keys", '{"__proto__": {"x": 1}, "constructor": 5, "format": "swonal-theme", "schemaVersion": 1, "id": "constructor", "name": "Proto", "version": 1, "dark": {"__proto__": "#000000", "toString": 1}}\n', True,
    note="__proto__ / constructor are plain keys and constructor is not a reserved id")
add("duplicate-keys-last-wins", '{"format": "swonal-theme", "schemaVersion": 1, "id": "first", "id": "second", "name": "Dup", "version": 1, "version": 2, "dark": {"textMuted": "#000000", "textMuted": "#9AA8BD"}}\n', True,
    note="a repeated key keeps its last value: id second, version 2, a readable textMuted")
add("name-trimmed", dump(base(name="  Sunrise  ", author="  Alex ")), True)
add("name-trim-kotlin-whitespace", '{"format":"swonal-theme","schemaVersion":1,"id":"trim-test","name":"' + B + 'u001cSunrise' + B + 'u3000","version":1,"dark":{}}\n', True,
    note="Kotlin's trim removes U+001C and U+3000 (JavaScript's trim keeps U+001C)")
add("name-line-separator-at-edges", '{"format":"swonal-theme","schemaVersion":1,"id":"sep-test","name":"' + B + 'u2028Slate' + B + 'u2029","version":1,"dark":{}}\n', True,
    note="line and paragraph separators at the edges are trimmed like other whitespace (inside a name they are rejected)")
add("name-zwnj-persian", '{"format":"swonal-theme","schemaVersion":1,"id":"zwnj","name":"\u0645\u06cc' + B + 'u200c\u062e\u0648\u0627\u0647\u0645","version":1,"dark":{}}\n', True,
    note="ZWNJ (U+200C) is allowed: Persian and other scripts need it")
add("name-emoji-zwj-sequence", '{"format":"swonal-theme","schemaVersion":1,"id":"zwj","name":"\U0001F469' + B + 'u200d\U0001F4BB Night","version":1,"dark":{}}\n', True,
    note="ZWJ (U+200D) is allowed: emoji sequences need it")
LONE = "text must not contain a lone surrogate"
add("name-lone-surrogate", '{"format":"swonal-theme","schemaVersion":1,"id":"surrogate","name":"A' + B + 'ud800","version":1,"dark":{}}\n', False, reason=LONE)
add("lone-low-surrogate-in-unknown-key", '{"format":"swonal-theme","schemaVersion":1,"id":"surrogate","name":"A","version":1,"dark":{},"notes":"x' + B + 'udc00"}\n', False, reason=LONE,
    note="anywhere in the file, not only in fields the codec reads")
add("lone-surrogate-in-a-key", '{"format":"swonal-theme","schemaVersion":1,"id":"surrogate","name":"A","version":1,"dark":{"' + B + 'ud83c":1}}\n', False, reason=LONE)
add("surrogate-pair-escaped-ok", '{"format":"swonal-theme","schemaVersion":1,"id":"pair","name":"Sun ' + B + 'ud83c' + B + 'udf05","version":1,"dark":{}}\n', True,
    note="an escaped pair is one character (an emoji)")
add("name-40-chars", dump(base(name="N" * 40)), True)
add("name-emoji", dump(base(name="Sunrise " + chr(0x1F305))), True)
add("hex-lowercase-and-alpha", dump(base(dark={"canvas": "#06090e", "elevated": "#b81a2438"})), True)
add("version-large", dump(base(version=2147483647)), True)
add("compact-one-line", json.dumps(base(), separators=(",", ":")), True, note="no newline at the end")
add("crlf-whitespace", dump(base()).replace("\n", "\r\n"), True)
add("escaped-slash", '{"format":"swonal' + B + '/theme","schemaVersion":1,"id":"x","name":"A' + B + '/B","version":1,"dark":{}}\n', False, reason='format must be "swonal-theme"')
add("escaped-format", '{"format":"swonal-' + B + 'u0074heme","schemaVersion":1,"id":"escaped","name":"Esc","version":1,"dark":{}}\n', True)

# --- not strict JSON
add("not-json-trailing-comma", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":1,"dark":{},}\n', False, reason="not a JSON object")
add("not-json-unquoted-value", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":1,"dark":{},"motion":fast}\n', False, reason="not a JSON object",
    note="kotlinx alone would read fast as a value")
add("not-json-raw-newline-in-string", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A\nB","version":1,"dark":{}}\n', False, reason="not a JSON object")
add("not-json-comment", '{"format":"swonal-theme", /* c */ "schemaVersion":1,"id":"a","name":"A","version":1,"dark":{}}\n', False, reason="not a JSON object")
add("not-json-single-quotes", "{'format':'swonal-theme'}\n", False, reason="not a JSON object")
add("not-json-bad-escape", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A' + B + 'x","version":1,"dark":{}}\n', False, reason="not a JSON object")
add("not-json-bom", chr(0xFEFF) + json.dumps(base()), False, reason="not a JSON object")
add("not-json-trailing-text", json.dumps(base()) + " x", False, reason="not a JSON object")
add("not-json-nbsp-whitespace", json.dumps(base()) + chr(0xA0), False, reason="not a JSON object")
add("not-json-leading-zero", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":01,"dark":{}}\n', False, reason="not a JSON object")
add("not-json-nan", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":NaN,"dark":{}}\n', False, reason="not a JSON object")
add("not-json-empty", "", False, reason="not a JSON object")
add("not-an-object-array", "[" + json.dumps(base()) + "]", False, reason="not a JSON object")
add("not-an-object-string", '"swonal-theme"', False, reason="not a JSON object")
deep = '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":1,"dark":{},"deep":' + "[" * 40 + "]" * 40 + "}"
add("too-deep", deep, False, reason="not a JSON object", note="nesting over 32 levels")
ok_deep = '{"format":"swonal-theme","schemaVersion":1,"id":"deep-ok","name":"A","version":1,"dark":{},"deep":' + "[" * 31 + "]" * 31 + "}"
add("deep-31-ok", ok_deep, True, note="the root object is level 1, so 31 nested arrays make 32")
add("deep-32-too-deep", ok_deep.replace("[" * 31, "[" * 32).replace("]" * 31, "]" * 32).replace('"deep-ok"', '"a"'), False,
    reason="not a JSON object", note="33 levels, one over: with deep-31-ok it pins both readers to exactly 32")

# --- fields
add("format-wrong", dump(base(format="swonal-skin")), False, reason='format must be "swonal-theme"')
add("schema-version-2", dump(base(schemaVersion=2)), False, reason="schemaVersion must be 1")
add("schema-version-string", dump(base(schemaVersion="1")), False, reason="schemaVersion must be 1")
add("schema-version-float", '{"format":"swonal-theme","schemaVersion":1.0,"id":"a","name":"A","version":1,"dark":{}}\n', False, reason="schemaVersion must be 1")
add("version-exponent", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":1e0,"dark":{}}\n', False, reason="version must be a whole number of at least 1")
add("version-float", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":2.0,"dark":{}}\n', False, reason="version must be a whole number of at least 1")
add("version-zero", dump(base(version=0)), False, reason="version must be a whole number of at least 1")
add("version-too-big", dump(base(version=2147483648)), False, reason="version must be a whole number of at least 1")
add("version-bool", dump(base(version=True)), False, reason="version must be a whole number of at least 1")
add("id-uppercase", dump(base(id="Sunrise")), False, reason="id must be 1-40 lowercase letters")
add("id-leading-dash", dump(base(id="-sunrise")), False, reason="id must be 1-40 lowercase letters")
add("id-41-chars", dump(base(id="a" * 41)), False, reason="id must be 1-40 lowercase letters")
add("id-trailing-newline", dump(base(id="sunrise\n")), False, reason="id must be 1-40 lowercase letters")
add("id-proto", dump(base(id="__proto__")), False, reason="id must be 1-40 lowercase letters")
add("id-missing", dump({k: v for k, v in base().items() if k != "id"}), False, reason="id must be 1-40 lowercase letters")
for rid in ["classic", "graphite", "midnight", "high-contrast"]:
    add("id-reserved-" + rid, dump(base(id=rid)), False, reason='id "%s" belongs to a built-in pack' % rid)
add("name-blank", dump(base(name="   ")), False, reason="name must be 1-40 characters")
add("name-41-chars", dump(base(name="N" * 41)), False, reason="name must be 1-40 characters")
add("name-number", dump(base(name=5)), False, reason="name must be 1-40 characters")
add("name-bidi-override", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"Sun' + B + 'u202erise","version":1,"dark":{}}\n', False, reason="name must not contain control or text-direction characters")
add("name-bidi-isolate", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"Sun' + B + 'u2067rise","version":1,"dark":{}}\n', False, reason="name must not contain control or text-direction characters")
add("name-arabic-letter-mark", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"Sun' + B + 'u061crise","version":1,"dark":{}}\n', False, reason="name must not contain control or text-direction characters")
add("name-c1-control", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"Sun' + B + 'u0085rise","version":1,"dark":{}}\n', False, reason="name must not contain control or text-direction characters")
add("name-tab-inside", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"Sun' + B + 'trise","version":1,"dark":{}}\n', False, reason="name must not contain control or text-direction characters")
HIDDEN = [("zero-width-space", "u200b"), ("bom", "ufeff"), ("soft-hyphen", "u00ad"), ("line-separator", "u2028")]
for label, esc in HIDDEN:
    add("name-" + label + "-inside", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"Sun' + B + esc + 'rise","version":1,"dark":{}}\n', False, reason="name must not contain control or text-direction characters")
add("name-bom-at-edge", '{"format":"swonal-theme","schemaVersion":1,"id":"bom-test","name":"' + B + 'ufeffSunrise","version":1,"dark":{}}\n', False, reason="name must not contain control or text-direction characters",
    note="Kotlin's trim keeps U+FEFF (JavaScript's trim removes it), so it stays and is rejected as a hidden character")
add("name-zwj-only", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"' + B + 'u200d","version":1,"dark":{}}\n', False, reason="name must contain a visible character")
add("author-number", dump(base(author=7)), False, reason="author must be text")
add("author-61-chars", dump(base(author="a" * 61)), False, reason="author must be at most 60 characters")
add("author-rtl-mark", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","author":"Al' + B + 'u200fex","version":1,"dark":{}}\n', False, reason="author must not contain control or text-direction characters")
for label, esc in HIDDEN:
    add("author-" + label + "-inside", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","author":"Al' + B + esc + 'ex","version":1,"dark":{}}\n', False, reason="author must not contain control or text-direction characters")
add("author-zwj-only", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","author":"' + B + 'u200d","version":1,"dark":{}}\n', False, reason="author must contain a visible character")
# A variation selector only picks how the character before it is drawn (CodeRabbit on #366).
add("name-variation-selector-only", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"' + B + 'ufe0f","version":1,"dark":{}}\n', False, reason="name must contain a visible character")
add("name-variation-selectors-and-nbsp", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"' + B + 'ufe00' + B + 'u00a0' + B + 'ufe0f","version":1,"dark":{}}\n', False, reason="name must contain a visible character",
    note="a no-break space between them is whitespace too, as Kotlin's isWhitespace() says")
add("author-supplementary-variation-selector-only", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","author":"' + B + 'udb40' + B + 'udd00","version":1,"dark":{}}\n', False, reason="author must contain a visible character",
    note="U+E0100, a variation selector outside the BMP, sent as a surrogate pair")
add("name-emoji-with-variation-selector", '{"format":"swonal-theme","schemaVersion":1,"id":"heart-night","name":"' + B + 'u2764' + B + 'ufe0f Night","author":"' + B + 'u845b' + B + 'udb40' + B + 'udd00","version":1,"dark":{}}\n', True,
    note="after a visible character a variation selector is fine")
add("dark-missing", dump({k: v for k, v in base().items() if k != "dark"}), False, reason="dark is required")
add("dark-null", dump(base(dark=None)), False, reason="dark is required")
add("dark-array", dump(base(dark=[])), False, reason="dark must be an object of colors")
add("dark-string", dump(base(dark="#000000")), False, reason="dark must be an object of colors")
add("dark-color-null", dump(base(dark={"canvas": None})), False, reason="dark.canvas must be a #RRGGBB or #AARRGGBB color")
add("dark-color-short", dump(base(dark={"canvas": "#FFF"})), False, reason="dark.canvas must be a #RRGGBB or #AARRGGBB color")
add("dark-color-no-hash", dump(base(dark={"textPrimary": "FFFFFF"})), False, reason="dark.textPrimary must be a #RRGGBB or #AARRGGBB color")
add("dark-color-number", dump(base(dark={"textMuted": 16777215})), False, reason="dark.textMuted must be a #RRGGBB or #AARRGGBB color")
add("dark-color-fullwidth-digit", '{"format":"swonal-theme","schemaVersion":1,"id":"a","name":"A","version":1,"dark":{"canvas":"#00000' + B + 'uff10"}}\n', False, reason="dark.canvas must be a #RRGGBB or #AARRGGBB color")
add("dark-first-bad-color-reported", dump(base(dark={"canvas": "#06090E", "textMuted": "bad", "textPrimary": "worse"})), False, reason="dark.textMuted must be")
add("light-array", dump(base(light=["#000000"])), False, reason="light must be an object of colors")
add("light-bad-color", dump(base(light={"dialog": "#12345"})), False, reason="light.dialog must be a #RRGGBB or #AARRGGBB color")
add("typography-number", dump(base(typography=5)), False, reason="typography must be an object")
add("typography-array", dump(base(typography=["inter"])), False, reason="typography must be an object")
add("typography-string", dump(base(typography="inter")), False, reason="typography must be an object")
add("family-number", dump(base(typography={"family": 1})), False, reason="typography.family must be text")
add("family-object", dump(base(typography={"family": {"id": "inter"}})), False, reason="typography.family must be text")
add("shape-string", dump(base(shape="round")), False, reason="shape must be an object")
add("shape-array", dump(base(shape=[])), False, reason="shape must be an object")
add("corners-bool", dump(base(shape={"corners": True})), False, reason="shape.corners must be text")
add("order-color-before-shape", dump(base(shape=5, dark={"canvas": "nope"})), False, reason="dark.canvas must be", note="colors are checked before typography and shape")
add("order-typography-before-shape", dump(base(shape=5, typography=5)), False, reason="typography must be an object")
add("order-shape-before-contrast", dump(base(shape=5, dark={"textPrimary": "#06090E"})), False, reason="shape must be an object")

# --- contrast
add("contrast-unreadable-text", dump(base(dark={"textPrimary": "#1A2030", "textMuted": "#141820"})), False,
    reason="contrast check failed: dark: textPrimary on canvas is", note="many failures: the reason names three and counts the rest")
add("contrast-canvas-translucent", dump(base(dark={"canvas": "#8006090E"})), False, reason="contrast check failed: dark: canvas must be opaque")
add("contrast-dark-canvas-too-light", dump(base(dark={"canvas": "#C8C8C8"})), False, reason="dark: canvas is too light for a dark variant")
add("contrast-light-canvas-too-dark", dump(base(light={"canvas": "#202020"})), False, reason="light: canvas is too dark for a light variant")
add("contrast-light-variant-fails", dump(base(light={"textMuted": "#C0C0C0"})), False, reason="contrast check failed: light: textMuted on canvas is")
add("contrast-warning-on-surface-bottom", dump(base(dark={"surfaceBottom": "#7A5200", "textPrimary": "#FFFFFF", "textMuted": "#E0E6EE"})), False,
    reason="contrast check failed: dark: warning text on surface bottom is",
    note="body text reads on this card bottom; the fixed warning, critical and success text don't")
add("contrast-translucent-text-composited", dump(base(dark={"textPrimary": "#40F8FAFC"})), False,
    reason="contrast check failed: dark: textPrimary on canvas is", note="#F8FAFC passes; at 25% alpha it is composited first and fails")
add("contrast-cards-over-center-glow", dump(base(dark={"canvasCenter": "#393939", "surfaceTop": "#32FFFFFF", "surfaceBottom": "#32FFFFFF", "gridLine": "#00000000"})), False,
    reason="contrast check failed: dark: textMuted on surface top over the canvas center is",
    note="see-through cards pass over the plain canvas but not over a bright center glow (no grid: textMuted directly on a line of Classic's grid over this grey glow fails on its own, 3.92:1)")
add("contrast-engaged-unit-label", dump(base(dark={"textPrimary": "#A6A6A6"})), False,
    reason="dial weight on the engaged disk center is",
    note="the weight passes on the bare accent tint; it and the unit label at 80% fail over the accent spotlight and disk glow (the unit label in results.json)")
add("contrast-pill-over-glow", dump(base(dark={"surfaceSolid": "#00000000"})), False,
    reason="contrast check failed: dark, Electric Cyan: dial weight on the engaged disk edge is",
    note="a see-through disk edge lets the accent glow through: the weight and unit label there fail, and the WEIGHT ON pill's white label with emerald (in results.json)")
add("contrast-dial-over-center-glow", dump(base(dark={"canvasCenter": "#303030", "textPrimary": "#F8F8F8"})), False,
    reason="dark, Electric Cyan: dial weight on the engaged disk center is 2.88:1, needs 3.02:1",
    note="passes over the canvas; the dial also sits over the brighter center glow (textMuted directly on a grid line over the glow fails first, 4.44:1)")
add("contrast-dialog-over-center-glow", dump(base(dark={"canvasCenter": "#393939", "dialog": "#32FFFFFF", "gridLine": "#00000000"})), False,
    reason="contrast check failed: dark: textMuted on dialog over the canvas center is",
    note="no grid: textMuted directly on a line of Classic's grid over this grey glow fails on its own")
add("contrast-pills-on-card-top", dump(base(dark={"surfaceTop": "#32FFFFFF", "elevated": "#20FFFFFF"})), False,
    reason="contrast check failed: dark: textMuted on elevated on a card top is",
    note="see-through pills on the see-through top of a card")
add("contrast-idle-disk-over-spotlight",
    dump(base(dark={"canvasCenter": "#06090E", "dialIdleCenter": "#3FFFFFFF", "dialIdleMid": "#3FFFFFFF", "dialIdleEdge": "#3FFFFFFF"})), False,
    reason="dark: motor status pill on the idle disk center is",
    note="a see-through idle disk passes over the canvas alone; Volt Lime's idle spotlight under it takes the amber pill below 4.5:1 (the engaged glow fading out as weight goes off fails the weight and unit label there too)")
add("contrast-idle-dial-over-center-glow",
    dump(base(dark={"canvasCenter": "#1E2A40", "dialIdleCenter": "#80FFFFFF", "dialIdleMid": "#80FFFFFF", "dialIdleEdge": "#80FFFFFF"})), False,
    reason="contrast check failed: dark: dial weight on the idle disk center is 1.63:1, needs 4.50:1",
    note="a half-see-through white idle disk, lowest over the lit center glow with the engaged glow fading out beneath it")
add("contrast-tick-ring-over-center-glow", dump(base(dark={"canvasCenter": "#4A5260"})), False,
    reason="contrast check failed: dark: textMuted on canvas center is",
    note="the idle tick ring is lost on a mid-grey center glow too (in results.json)")
add("contrast-accent-ink-over-center-glow", dump(base(dark={"canvasCenter": "#1A2440"})), False,
    reason="contrast check failed: dark, Dark Blue: accent ink on canvas center is 2.29:1, needs 2.55:1",
    note="everything else reads on a navy center glow; Dark Blue accent ink on it doesn't")
# Between gradient stops (CodeRabbit on #367): a point between two stops can read worse than both.
add("contrast-idle-disk-between-stops",
    dump(base(light={"dialIdleCenter": "#0BE083", "dialIdleMid": "#FEA901", "dialIdleEdge": "#FEA901"})), False,
    reason="contrast check failed: light: motor status pill on the idle disk between center and mid is",
    note="two opaque stops that each pass blend to a darker color between them; it is the only failure")
add("contrast-idle-disk-unpremultiplied",
    dump(base(dark={"dialIdleCenter": "#00FFFFFF", "dialIdleMid": "#000000", "dialIdleEdge": "#000000"})), False,
    reason="contrast check failed: dark: dial weight on the idle disk center is",
    note="a transparent white stop shows the backdrop (and the engaged glow as weight goes off, so the center fails); Android 6 blends the disk unpremultiplied, so between the stops it is grey and reads worst (results.json)")
add("contrast-backdrop-between-ends", dump(base(light={"canvas": "#F300CD", "canvasCenter": "#2D9A19"})), False,
    reason="contrast check failed: light: textMuted on canvas is",
    note="magenta and green each give textPrimary about 4.8:1; blended between them, about 3:1 (textPrimary on canvas between center and edge, in results.json)")
add("contrast-card-between-ends", dump(base(light={"surfaceTop": "#F300CD", "surfaceBottom": "#2D9A19"})), False,
    reason="light: textPrimary on surface between top and bottom is",
    note="the same two colors as the card gradient's top and bottom")
add("contrast-engaged-disk-between",
    dump(base(light={"canvas": "#FEA901", "canvasCenter": "#FEA901", "surfaceSolid": "#0BE083"})), False,
    reason="contrast check failed",
    note="with Hyper Pink the engaged unit label passes at the disk's center and edge and fails between them (in results.json)")
# Each gradient in the space Android 6 draws it in (Neon review of the fix).
add("contrast-backdrop-unpremultiplied", dump(base(dark={"canvasCenter": "#00FFFFFF"})), False,
    reason="contrast check failed: dark: textMuted on canvas between center and edge is",
    note="a transparent white center glow shows as the canvas at both ends; Skia blends it unpremultiplied, grey between them")
add("card-premultiplied-passes", dump(base(dark={"surfaceTop": "#00FFFFFF", "surfaceBottom": "#0C121E"})), True,
    note="a transparent white card top over an opaque dark bottom: HWUI blends the card premultiplied, so it stays dark between them")
add("contrast-award-gold-over-glow", dump(base(dark={"canvasCenter": "#606060", "dialog": "#32FFFFFF"})), False,
    reason="contrast check failed",
    note="a see-through dialog over a mid-grey center glow: award gold fails there, not over the plain canvas (in results.json)")
# CodeRabbit on #366: the pack's grid, and the idle disk as weight goes off.
add("contrast-grid-line-white",
    dump(base(id="bright-grid", dark=dict(json.load(open(os.path.join(os.path.dirname(D), "builtins", "high-contrast.json")))["dark"], gridLine="#FFFFFF"))), False,
    reason="contrast check failed: dark: textPrimary on grid line on canvas is 1.00:1, needs 4.50:1",
    note="High Contrast's dark colors with a white grid: its white text is invisible on a grid line (only text directly on a grid line fails, in results.json)")
add("contrast-card-over-grid-line",
    dump(base(dark={"canvasCenter": "#06090E", "surfaceTop": "#32FFFFFF", "surfaceBottom": "#32FFFFFF"})), False,
    reason="contrast check failed: dark, ",
    note="a 20% white card over Classic's grid: textMuted reads 4.51:1 on it, 3.88:1 with a grid line under it, and isn't measured there; only accent ink on so light a card fails (results.json)")
add("contrast-idle-disk-as-weight-goes-off",
    dump(base(dark={"canvasCenter": "#06090E", "dialIdleCenter": "#2FFFFFFF", "dialIdleMid": "#2FFFFFFF", "dialIdleEdge": "#2FFFFFFF"})), False,
    reason="contrast check failed: dark: dial weight on the idle disk center is 2.78:1, needs 4.50:1",
    note="passes over each swatch's idle spotlight; the engaged spotlight and glow at the start of their fade show through it")
add("contrast-engaged-weight-across-disk",
    dump(base(light={"canvas": "#F300CD", "canvasCenter": "#F300CD", "surfaceSolid": "#2D9A19"})), False,
    reason="contrast check failed",
    note="before the glow comes up, Volt Lime's tint and the green edge each keep the weight above 4.5:1; the disk between them doesn't (in results.json)")

# Near the 4.5:1 line, computed so both implementations must agree to the last digit of the colors.
add("near-light-text-pass", dump(base(light={"textMuted": "#666687", "gridLine": "#00000000"})), True,
    note="textMuted on elevated is 4.506:1 (no grid: directly on a line of Classic's light grid it reads 4.39:1)")
add("near-light-text-fail", dump(base(light={"textMuted": "#666688", "gridLine": "#00000000"})), False,
    reason="contrast check failed: light: textMuted on elevated is 4.50:1, needs 4.50:1", note="4.4993:1, printed as 4.50")
add("near-alpha-pass", dump(base(dark={"textPrimary": "#E7F8FAFC"})), True, note="translucent text, composited before measuring")
add("near-alpha-fail", dump(base(dark={"textPrimary": "#E6F8FAFC"})), False,
    reason="contrast check failed: dark, Electric Cyan: dial weight on the engaged disk center is 3.00:1, needs 3.02:1",
    note="the weight over the cyan spotlight and disk glow, held to 90% of Classic's 3.36:1")
add("near-dial-pass", dump(base(dark={"dialIdleCenter": "#454545"})), True)
add("near-dial-fail", dump(base(dark={"dialIdleCenter": "#464646"})), False,
    reason="contrast check failed: dark: motor status pill on the idle disk center is 4.49:1, needs 4.50:1")

# --- size
def padded(total, name="Pad"):
    head = json.dumps(base(id="padded", name=name), separators=(",", ":"), ensure_ascii=False)
    # pad with spaces inside the object, before the closing brace
    body = head[:-1]
    tail = "}"
    pad = total - len((body + tail).encode("utf-8"))
    assert pad >= 0
    return body + " " * pad + tail
add("size-at-cap", padded(65536), True, note="exactly 65536 UTF-8 bytes")
add("size-one-over", padded(65537), False, reason="larger than 64 KiB")
t = padded(65537, name="Pad" + chr(0xE9))  # e-acute is 2 UTF-8 bytes, 1 UTF-16 unit
assert len(t) == 65536
add("size-multibyte-over", t, False, reason="larger than 64 KiB", note="65536 characters but 65537 UTF-8 bytes")

json.dump({"generatedBy": "see README.md (fixtures are hand-designed, written by a script, then committed)", "fixtures": exp},
          open(os.path.join(D, "expectations.json"), "w"), indent=2, ensure_ascii=True)
open(os.path.join(D, "expectations.json"), "a").write("\n")
print(len(exp))
