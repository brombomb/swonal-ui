package com.swonal.kiosk.layout

import com.swonal.kiosk.theme.StrictJson
import com.swonal.kiosk.theme.ThemePackCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

sealed class LayoutParseResult {
    /** An accepted layout. [warnings] say what was ignored or replaced, and when not everything fits at once. */
    data class Ok(val layout: ScreenLayout, val warnings: List<String> = emptyList()) : LayoutParseResult()

    /**
     * A refused file, with everything found wrong in it, each as one line that says what to do about it. [warnings]
     * say what was ignored or skipped on the way: a misspelled widget's name is there.
     */
    data class Rejected(val problems: List<String>, val warnings: List<String> = emptyList()) : LayoutParseResult()
}

/**
 * Reads layout files. The format is described in `docs/LAYOUTS.md`.
 *
 * Like a theme pack, the text must be strict JSON ([StrictJson]). So that a file made for a newer swonal can still
 * load, four things are passed over with a warning: an unknown key at the top of the file, an unknown key on a widget
 * or panel (it is shown without what the key asks), a widget this app doesn't have (a required one is then caught as
 * missing) and a version it doesn't have (the usual one is drawn). Everything else unknown refuses the file, so that
 * typing mistakes are found. Of `screens`, only `workout` is read. A `when` with a condition this app doesn't know,
 * or in a place that has no rules, is passed over with a warning too: the widget is shown.
 *
 * The file is read in two steps. First its shape and names, here; only when those are right, the rules
 * ([ScreenLayoutChecker]): what has to be on the screen, and whether it fits.
 */
object ScreenLayoutCodec {
    const val FORMAT = "swonal-layout"
    const val SCHEMA_VERSION = 1

    /** The size cap, on the UTF-8 bytes of the JSON text. */
    const val MAX_BYTES = 32 * 1024
    const val MAX_LABEL_LENGTH = 16

    /** Widgets side by side in a row. */
    const val MAX_COLUMNS = 3

    /** Widgets side by side in the top bar. */
    const val MAX_BAR_ITEMS = 6
    const val MAX_ROWS = 10

    /** Widgets under each other in one column, and widgets in one panel. */
    const val MAX_STACK = 6

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9-]{0,39}$")
    private val ROOT_KEYS = setOf(
        "\$schema", "format", "schemaVersion", "id", "name", "author", "version", "screens"
    )

    private const val WORKOUT = "workout"

    /** Where a widget can have a `when`. */
    private val RULE_AREAS = listOf(LayoutArea.UPPER, LayoutArea.LOWER, LayoutArea.BOTTOM)

    /** Screens the format has a name for, that this app doesn't draw from a file. */
    private val OTHER_SCREENS = listOf("profile", "home", "summary")

    /** What someone might call the weight control where a widget or an area goes. */
    private val WEIGHT_NAMES = setOf("weightControl", "weight-control", "dial")

    fun parse(text: String): LayoutParseResult {
        // Every character is at least one UTF-8 byte, so a long text is over the cap without encoding it.
        if (text.length > MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return rejected("The file is larger than ${MAX_BYTES / 1024} KiB.")
        }
        if (text.startsWith(BYTE_ORDER_MARK)) {
            return rejected("The file starts with a hidden mark some editors add. Save it again as UTF-8 \"without BOM\".")
        }
        val root = (if (StrictJson.isValid(text)) runCatching { Json.parseToJsonElement(text) }.getOrNull() else null) as? JsonObject
            ?: return rejected("This isn't a JSON object. Check for a missing comma or quote, a comma after the last item, or a comment.")
        if (StrictJson.hasLoneSurrogate(text) || StrictJson.hasLoneSurrogate(root)) {
            return rejected("The text holds half of a character pair (a broken `\\u` escape).")
        }
        if (root["format"].text() != FORMAT) return rejected("This isn't a layout file: `format` must be \"$FORMAT\".")
        val schemaVersion = root["schemaVersion"].wholeNumber()
        if (schemaVersion != null && schemaVersion > SCHEMA_VERSION) {
            return rejected("This layout was made for a newer swonal (`schemaVersion` $schemaVersion, this one reads $SCHEMA_VERSION). Update swonal to use it.")
        }
        if (schemaVersion != SCHEMA_VERSION) return rejected("`schemaVersion` must be $SCHEMA_VERSION.")
        return Reader().read(root)
    }

    private fun rejected(problem: String) = LayoutParseResult.Rejected(listOf(problem))

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A plain integer literal (`3`, not `3.0` or `"3"`), else null. */
    private fun JsonElement?.wholeNumber(): Int? =
        (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.let { StrictJson.plainInt(it.content) }

    private fun isAbsent(element: JsonElement?) = element == null || element == JsonNull

    /** Reads one file, collecting every problem instead of stopping at the first. */
    private class Reader {
        private val problems = LinkedHashSet<String>()
        private val warnings = LinkedHashSet<String>()

        fun read(root: JsonObject): LayoutParseResult {
            for (key in root.keys - ROOT_KEYS) {
                warnings += "`${shown(key)}` isn't something this swonal reads, so it was ignored." + closest(key, ROOT_KEYS)
            }
            val id = root["id"].text()?.takeIf { ID_PATTERN.matches(it) }
                ?: problem("`id` must be 1-40 lowercase letters, digits or dashes, starting with a letter or digit.", "")
            val name = label(root["name"], "`name`", ThemePackCodec.MAX_NAME_LENGTH)
            val author = if (isAbsent(root["author"]) || root["author"].text()?.let { it.isBlank() && !ThemePackCodec.hasHiddenCharacters(it) } == true) "" else {
                label(root["author"], "`author`", ThemePackCodec.MAX_AUTHOR_LENGTH)
            }
            val version = root["version"].wholeNumber()?.takeIf { it >= 1 }
                ?: problem("`version` must be a whole number of at least 1.", 1)

            val workout = workoutScreen(root["screens"])
            var control = WeightControl(WeightStyle.CLASSIC, WeightPlace.MIDDLE)
            var guided = LayoutScreens(AreaSet())
            var freeLift: LayoutScreens? = null
            if (workout != null) {
                unknownKeys(workout, setOf("weightControl", "areas", "moments", "freeLift"), "screens.workout.")
                control = weightControl(workout["weightControl"]) ?: control
                val areas = workout["areas"]
                guided = LayoutScreens(
                    if (isAbsent(areas)) problem("`areas` is missing: it says what is on the screen.", AreaSet()) else areaSet(areas, "`areas`"),
                    moments(workout["moments"], "")
                )
                freeLift = freeLift(workout["freeLift"])
            }
            if (problems.isNotEmpty()) return rejected()

            val layout = ScreenLayout(id, name, version, author, control, guided, freeLift)
            // Without the rules: a `when` changes nothing about what is where or how much room it takes.
            val placed = layout.withoutRules()
            val broken = ScreenLayoutChecker.problems(placed)
            return if (broken.isEmpty()) {
                layout.mixedRules.forEach {
                    warnings += "`${it.id}` has a different `when` in different places or moments, which isn't drawn yet, so it is always shown."
                }
                LayoutParseResult.Ok(layout, warnings.toList() + ScreenLayoutChecker.warnings(placed))
            } else {
                problems += broken
                rejected()
            }
        }

        private fun rejected() = LayoutParseResult.Rejected(problems.toList(), warnings.toList())

        private fun <T> problem(text: String, instead: T): T {
            problems += text
            return instead
        }

        private fun unknownKeys(obj: JsonObject, known: Set<String>, prefix: String) {
            for (key in obj.keys - known) {
                problems += "`$prefix${shown(key)}` isn't a key a layout file has there. Remove it, or check the spelling." + closest(key, known)
            }
        }

        /** Keys on one widget or panel that this app doesn't know: a newer swonal's. It is shown as if they weren't there. */
        private fun ignoredKeys(obj: JsonObject, known: Set<String>, where: String, name: String?) {
            for (key in obj.keys - known) {
                val on = name?.let { " on `${shown(it)}`" }.orEmpty()
                warnings += "$where: `${shown(key)}`$on isn't something this swonal reads, so it was ignored." + closest(key, known)
            }
        }

        private fun workoutScreen(element: JsonElement?): JsonObject? {
            val screens = element as? JsonObject
            for (key in screens?.keys.orEmpty() - WORKOUT) {
                if (key in OTHER_SCREENS) {
                    warnings += "`screens.$key` was ignored: this swonal doesn't draw that screen."
                } else {
                    val known = listOf(WORKOUT) + OTHER_SCREENS
                    problems += "There is no screen `${shown(key)}`. Use ${oneOf(known)}." + closest(key, known)
                }
            }
            return screens?.get(WORKOUT) as? JsonObject ?: problem(
                "This layout has no workout screen. Put `weightControl` and `areas` in `screens.workout`.", null
            )
        }

        private fun weightControl(element: JsonElement?): WeightControl? {
            val obj = element as? JsonObject ?: return problem(
                "`weightControl` is missing. Add `\"weightControl\": { \"style\": \"classic\", \"place\": \"middle\" }`.", null
            )
            unknownKeys(obj, setOf("style", "place", "surface", "inside"), "weightControl.")
            val style = named(obj["style"], "`weightControl.style`", WeightStyle.values().map { it.id }, WeightStyle::fromId)
            val place = named(obj["place"], "`weightControl.place`", WeightPlace.values().map { it.id }, WeightPlace::fromId)
            val surface = if (isAbsent(obj["surface"])) WeightSurface.SOLID else {
                named(obj["surface"], "`weightControl.surface`", WeightSurface.values().map { it.id }, WeightSurface::fromId)
            }
            val inside = if (isAbsent(obj["inside"])) WeightInside.NONE else {
                named(obj["inside"], "`weightControl.inside`", WeightInside.values().map { it.id }, WeightInside::fromId)
            }
            if (style == null || place == null || surface == null || inside == null) return null
            if (place == WeightPlace.BAR && style != WeightStyle.BAR) {
                return problem("`weightControl.place` \"bar\" is only for the `bar` style.", null)
            }
            return WeightControl(style, place, surface, inside)
        }

        private fun label(element: JsonElement?, what: String, max: Int): String {
            val raw = element.text()
            val text = raw?.trim()
            return when {
                // Before trimming, which would take control characters off the ends unseen.
                raw != null && ThemePackCodec.hasHiddenCharacters(raw) -> problem("$what must not contain control or text-direction characters.", "")
                text.isNullOrEmpty() || text.length > max -> problem("$what must be 1-$max characters of text.", "")
                !ThemePackCodec.hasVisibleCharacter(text) -> problem("$what must contain a visible character.", "")
                else -> text
            }
        }

        private fun <T> named(element: JsonElement?, what: String, ids: List<String>, find: (String) -> T?): T? {
            val id = element.text() ?: return problem("$what must be ${oneOf(ids)}.", null)
            return find(id) ?: problem("$what is \"${shown(id)}\", which this swonal doesn't have. Use ${oneOf(ids)}.", null)
        }

        private fun freeLift(element: JsonElement?): LayoutScreens? {
            if (isAbsent(element)) return null
            val obj = element as? JsonObject ?: return problem("`freeLift` must be an object with `areas`, `moments` or both.", null)
            if (obj.keys.any { it in WEIGHT_NAMES }) problem(fixedWeightControl("`freeLift`"), Unit)
            unknownKeys(JsonObject(obj - WEIGHT_NAMES), setOf("areas", "moments"), "freeLift.")
            val areas = if (isAbsent(obj["areas"])) AreaSet() else areaSet(obj["areas"], "`freeLift.areas`")
            return LayoutScreens(areas, moments(obj["moments"], "freeLift."))
        }

        private fun moments(element: JsonElement?, prefix: String): Map<LayoutMoment, AreaSet> {
            if (isAbsent(element)) return emptyMap()
            val obj = element as? JsonObject
                ?: return problem("`${prefix}moments` must be an object, such as `{ \"rest\": { \"upper\": [\"rest\"] } }`.", emptyMap())
            val out = LinkedHashMap<LayoutMoment, AreaSet>()
            for ((key, value) in obj) {
                val moment = LayoutMoment.fromId(key)
                if (moment == null) {
                    val ids = LayoutMoment.values().map { it.id }
                    problem("There is no moment `${shown(key)}`. Use ${oneOf(ids)}." + closest(key, ids), Unit)
                } else {
                    out[moment] = areaSet(value, "`${prefix}moments.$key`", inMoment = true)
                }
            }
            return out
        }

        private fun fixedWeightControl(where: String) =
            "$where can't change the weight control: it keeps one place and size on the whole workout screen. " +
                "Set it once, in `screens.workout.weightControl`."

        private fun areaSet(element: JsonElement?, where: String, inMoment: Boolean = false): AreaSet {
            val obj = element as? JsonObject ?: return problem("$where must be an object of areas.", AreaSet())
            val rows = LinkedHashMap<LayoutArea, List<LayoutRow>>()
            var back: BackLayer? = null
            for ((key, value) in obj) {
                val area = LayoutArea.fromId(key)
                when {
                    key == LayoutArea.BACK -> back = backLayer(value, where)
                    area != null -> rows[area] = rows(area, value, "$where, `$key`")
                    key in WEIGHT_NAMES -> problem(
                        if (inMoment) fixedWeightControl(where)
                        else "$where names `$key`, which isn't an area. The weight control has its own `weightControl` part in `screens.workout`.",
                        Unit
                    )
                    else -> {
                        val ids = LayoutArea.values().map { it.id } + LayoutArea.BACK
                        problem("$where names the area `${shown(key)}`, which doesn't exist. Use ${oneOf(ids)}." + closest(key, ids), Unit)
                    }
                }
            }
            return AreaSet(rows, back)
        }

        private fun backLayer(element: JsonElement, where: String): BackLayer {
            val shape = "$where, `back` must look like `{ \"show\": \"demo\", \"dim\": 40 }`."
            val obj = element as? JsonObject ?: return problem(shape, BackLayer.DEFAULT)
            unknownKeys(obj, setOf("show", "dim"), "back.")
            val show = named(obj["show"], "$where, `back.show`", BackLayer.Show.values().map { it.id }, BackLayer.Show::fromId)
            val dim = if (isAbsent(obj["dim"])) 0 else obj["dim"].wholeNumber()?.takeIf { it in 0..100 }
                ?: problem("$where, `back.dim` must be a whole number from 0 (clear) to 100 (black).", 0)
            return if (show == null) BackLayer.DEFAULT else BackLayer(show, dim)
        }

        private fun rows(area: LayoutArea, element: JsonElement, where: String): List<LayoutRow> {
            if (area == LayoutArea.EDGES) {
                // One widget, written without a list; an empty list clears the area.
                if (element is JsonArray && element.isEmpty()) return emptyList()
                if (element is JsonArray) return problem("$where holds one widget, not a list. Write it without the [ ].", emptyList())
                return listOfNotNull(item(area, element, where)).map { LayoutRow(listOf(listOf(it))) }
            }
            val list = element as? JsonArray ?: return problem("$where must be a list, such as `[\"exercise\"]`.", emptyList())
            if (area == LayoutArea.TOP) {
                if (list.isEmpty()) return emptyList()
                if (list.size > MAX_BAR_ITEMS) problem("$where has ${list.size} widgets side by side; $MAX_BAR_ITEMS is the most.", Unit)
                val items = list.mapNotNull { single(area, it, where, "The top bar is one row, side by side.") }
                return if (items.isEmpty()) emptyList() else listOf(LayoutRow(items.map { listOf(it) }))
            }
            if (list.size > MAX_ROWS) problem("$where has ${list.size} rows; $MAX_ROWS is the most.", Unit)
            if (area == LayoutArea.LEFT || area == LayoutArea.RIGHT) {
                return list.mapNotNull { single(area, it, where, "Beside the weight control there is only room for widgets under each other.") }
                    .map { LayoutRow(listOf(listOf(it))) }
            }
            return list.mapNotNull { row(area, it, where) }
        }

        /** An item where a list isn't allowed; [why] says so. */
        private fun single(area: LayoutArea, element: JsonElement, where: String, why: String): LayoutItem? =
            if (element is JsonArray) problem("$where has a list inside the list. $why", null) else item(area, element, where)

        /** A widget on its own, or a list of columns; a column is a widget or a list of widgets under each other. */
        private fun row(area: LayoutArea, element: JsonElement, where: String): LayoutRow? {
            if (element !is JsonArray) return item(area, element, where)?.let { LayoutRow(listOf(listOf(it))) }
            if (element.isEmpty()) return problem("$where has an empty row. Remove it.", null)
            if (element.size > MAX_COLUMNS) problem("$where has a row of ${element.size}; $MAX_COLUMNS side by side is the most.", Unit)
            val columns = element.mapNotNull { column ->
                when {
                    column !is JsonArray -> item(area, column, where)?.let { listOf(it) }
                    column.isEmpty() -> problem("$where has an empty column. Remove it.", null)
                    else -> {
                        if (column.size > MAX_STACK) problem("$where has ${column.size} widgets under each other in one column; $MAX_STACK is the most.", Unit)
                        column.mapNotNull {
                            single(area, it, where, "A row can hold columns, and a column can hold widgets, but no further.")
                        }.takeIf { it.isNotEmpty() }
                    }
                }
            }
            return if (columns.isEmpty()) null else LayoutRow(columns)
        }

        private fun item(area: LayoutArea, element: JsonElement, where: String): LayoutItem? {
            if (element is JsonObject && "panel" in element) return panel(area, element, where)
            val item = widget(element, where, area) ?: return null
            // Planned as the `dots` version (#438). Until then, say so rather than only where it fits.
            if (area == LayoutArea.EDGES && item.widget == LayoutWidget.ARM_SETUP) {
                return problem(
                    "$where: `arm-setup` along the `edges` (the arm dots, #438) isn't drawn yet. " +
                        "For now put `arm-setup` in `upper`, `lower` or `bottom`.", null
                )
            }
            if (area !in item.version.areas) {
                val other = item.widget.versions.filter { area in it.areas }
                val tip = if (other.isNotEmpty()) {
                    "Its version ${oneOf(other.map { it.id }, quote = "`")} can."
                } else {
                    "It fits in ${oneOf(LayoutArea.values().filter { a -> item.widget.versions.any { a in it.areas } }.map { it.id }, quote = "`")}."
                }
                return problem("$where: `${item.widget.id}` can't go there. $tip", null)
            }
            return item
        }

        /**
         * A widget's entry in [area] (null: in a panel), or null when it has a problem or is a widget this app doesn't
         * have, which is skipped.
         */
        private fun widget(element: JsonElement, where: String, area: LayoutArea?): LayoutItem.Widget? {
            val obj = element as? JsonObject
            if (obj != null) ignoredKeys(obj, setOf("widget", "version", "when"), where, obj["widget"].text())
            val id = (if (obj != null) obj["widget"] else element).text()
                ?: return problem("$where: each entry is a widget's name, `{ \"widget\": …, \"version\": … }` or `{ \"panel\": …, \"opens\": [ … ] }`.", null)
            if (id in WEIGHT_NAMES) {
                return problem("$where: the weight control doesn't go in an area. It has its own `weightControl` part in `screens.workout`.", null)
            }
            val widget = LayoutWidget.fromId(id)
            if (widget == null) {
                warnings += "$where: this swonal has no widget `${shown(id)}`, so it was skipped." +
                    closest(id, LayoutWidget.values().map { it.id })
                return null
            }
            val rule = if (obj == null || isAbsent(obj["when"])) emptySet() else rule(obj.getValue("when"), widget, area, where)
            if (obj == null || isAbsent(obj["version"])) return LayoutItem.Widget(widget, whenAll = rule)
            val asked = obj["version"].text() ?: return problem("$where: the version of `$id` must be its name, in quotes.", null)
            val version = widget.version(asked) ?: run {
                // A version that fits where this one was asked for. With none, the problem that follows says where it fits.
                val fits = widget.versions.firstOrNull { if (area == null) it.inPanel else area in it.areas }
                if (fits != null) warnings += "$where: `$id` has no version `${shown(asked)}` in this swonal, so it's drawn as `${fits.id}`."
                fits ?: widget.defaultVersion
            }
            return LayoutItem.Widget(widget, version, rule)
        }

        /** The conditions of a widget's `when`, or none where the widget is to be shown all the same. */
        private fun rule(element: JsonElement, widget: LayoutWidget, area: LayoutArea?, where: String): Set<WhenCondition> {
            val ignored = when {
                widget.level != LayoutLevel.Optional -> "a widget a layout has to have is always shown."
                area == null -> "a widget in a panel is always shown."
                area !in RULE_AREAS -> "it only works in ${oneOf(RULE_AREAS.map { it.id }, "and", "`")}."
                else -> null
            }
            if (ignored != null) {
                warnings += "$where: `when` on `${widget.id}` was ignored: $ignored"
                return emptySet()
            }
            val parts = (element as? JsonArray) ?: listOf(element)
            // A later swonal may write more than names here, such as `{ "not": "arms-off" }`: shown, like an unknown name.
            val (newer, plain) = parts.partition { it is JsonObject || it is JsonArray }
            val names = plain.map { it.text() }
            if (parts.isEmpty() || names.any { it == null }) {
                return problem(
                    "$where: `when` on `${widget.id}` must be a condition's name, such as \"even-lift\", or a list of names. " +
                        "Fix it, or remove `when`.", emptySet()
                )
            }
            if (newer.isNotEmpty()) {
                warnings += "$where: `when` on `${widget.id}` has a condition in a form this swonal doesn't know, so the widget is always shown."
                return emptySet()
            }
            val known = WhenCondition.values().map { it.id }
            val unknown = names.filterNotNull().filter { WhenCondition.fromId(it) == null }
            unknown.forEach {
                warnings += "$where: this swonal doesn't know the condition `${shown(it)}` in `when` on `${widget.id}`, " +
                    "so the widget is always shown." + closest(it, known)
            }
            // Any of a list is enough, and one that can't be told may hold: showing is safer than hiding.
            return if (unknown.isEmpty()) names.mapNotNull { WhenCondition.fromId(it!!) }.toSet() else emptySet()
        }

        private fun panel(area: LayoutArea, obj: JsonObject, where: String): LayoutItem? {
            if (!isAbsent(obj["when"])) {
                warnings += "$where: `when` on a panel was ignored: its button is always shown."
            }
            ignoredKeys(obj, setOf("panel", "opens", "when"), where, obj["panel"].text())
            if (area == LayoutArea.EDGES) return problem("$where: a panel's button can't go there.", null)
            val label = label(obj["panel"], "$where: a panel's name", MAX_LABEL_LENGTH)
            val list = obj["opens"] as? JsonArray
            if (list == null || list.isEmpty()) return problem("$where: the panel \"$label\" needs `opens`, a list of the widgets in it.", null)
            if (list.size > MAX_STACK) problem("$where: the panel \"$label\" opens ${list.size} widgets; $MAX_STACK is the most.", Unit)
            val opens = list.mapNotNull {
                if (it is JsonObject && "panel" in it) {
                    problem("$where: the panel \"$label\" holds another panel. Everything has to be one tap away.", null)
                } else {
                    widget(it, "$where, panel \"$label\"", null)?.let { item -> inPanel(item, where, label) }
                }
            }
            return if (opens.isEmpty()) null else LayoutItem.Panel(label, opens)
        }

        private fun inPanel(item: LayoutItem.Widget, where: String, label: String): LayoutItem.Widget? {
            if (item.version.inPanel) return item
            val other = item.widget.versions.filter { it.inPanel }
            val tip = if (other.isEmpty()) "" else " Its version ${oneOf(other.map { it.id }, quote = "`")} can."
            return problem("$where: `${item.widget.id}` can't go in a panel (\"$label\").$tip", null)
        }
    }

    private const val BYTE_ORDER_MARK = '\uFEFF'

    /** [text] from the file as it can be shown in a message: short, and without hidden characters. */
    private fun shown(text: String): String =
        text.filterNot { ThemePackCodec.hasHiddenCharacters(it.toString()) || it == '`' }.let { if (it.length > 30) it.take(30) + "…" else it }

    internal fun oneOf(ids: List<String>, last: String = "or", quote: String = "\""): String {
        val quoted = ids.map { "$quote$it$quote" }
        return if (quoted.size < 2) quoted.joinToString("") else quoted.dropLast(1).joinToString(", ") + " $last " + quoted.last()
    }

    /** " Did you mean `x`?" for the nearest of [ids] when [text] looks like a typing mistake, else nothing. */
    private fun closest(text: String, ids: Collection<String>): String {
        if (text.length > 40) return ""
        val typed = text.lowercase()
        val best = ids.minByOrNull { distance(typed, it.lowercase()) } ?: return ""
        return if (distance(typed, best.lowercase()) <= 2 && best.length > 3) " Did you mean `$best`?" else ""
    }

    private fun distance(a: String, b: String): Int {
        var row = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val next = IntArray(b.length + 1)
            next[0] = i
            for (j in 1..b.length) {
                next[j] = minOf(next[j - 1] + 1, row[j] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            row = next
        }
        return row[b.length]
    }
}
