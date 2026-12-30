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
    /** An accepted layout. [warnings] name keys that were skipped, and say when not everything fits at once. */
    data class Ok(val layout: ScreenLayout, val warnings: List<String> = emptyList()) : LayoutParseResult()

    /** A refused file, with everything found wrong in it, each as one line that says what to do about it. */
    data class Rejected(val problems: List<String>) : LayoutParseResult()
}

/**
 * Reads layout files. The format is described in `docs/LAYOUTS.md`.
 *
 * Like a theme pack, the text must be strict JSON ([StrictJson]). Unlike one, a name this app doesn't know
 * (an area, moment, widget, version or dial) refuses the file: leaving a widget out quietly would show a
 * screen its author never made. An unknown key beside the known ones is skipped with a warning.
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
        "\$schema", "format", "schemaVersion", "id", "name", "author", "version", "dial", "areas", "moments", "freeLift"
    )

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
            skipUnknown(root, ROOT_KEYS, "")
            val id = root["id"].text()?.takeIf { ID_PATTERN.matches(it) }
                ?: problem("`id` must be 1-40 lowercase letters, digits or dashes, starting with a letter or digit.", "")
            val name = label(root["name"], "`name`", ThemePackCodec.MAX_NAME_LENGTH)
            val author = if (isAbsent(root["author"]) || root["author"].text()?.isBlank() == true) "" else {
                label(root["author"], "`author`", ThemePackCodec.MAX_AUTHOR_LENGTH)
            }
            val version = root["version"].wholeNumber()?.takeIf { it >= 1 }
                ?: problem("`version` must be a whole number of at least 1.", 1)

            var style = DialStyle.CLASSIC
            var place = DialPlace.MIDDLE
            val dial = root["dial"]
            if (dial !is JsonObject) {
                problem("`dial` is missing. Add `\"dial\": { \"style\": \"classic\", \"place\": \"middle\" }`.", Unit)
            } else {
                skipUnknown(dial, setOf("style", "place"), "dial.")
                style = named(dial["style"], "`dial.style`", DialStyle.values().map { it.id }, DialStyle::fromId) ?: style
                place = named(dial["place"], "`dial.place`", DialPlace.values().map { it.id }, DialPlace::fromId) ?: place
            }

            val areas = root["areas"]
            val guided = LayoutScreens(
                if (isAbsent(areas)) problem("`areas` is missing: it says what is on the screen.", AreaSet()) else areaSet(areas, "`areas`"),
                moments(root["moments"], "")
            )
            val freeLift = freeLift(root["freeLift"])
            if (problems.isNotEmpty()) return LayoutParseResult.Rejected(problems.toList())

            val layout = ScreenLayout(id, name, version, author, style, place, guided, freeLift)
            val broken = ScreenLayoutChecker.problems(layout)
            return if (broken.isEmpty()) {
                LayoutParseResult.Ok(layout, warnings.toList() + ScreenLayoutChecker.warnings(layout))
            } else {
                LayoutParseResult.Rejected(broken)
            }
        }

        private fun <T> problem(text: String, instead: T): T {
            problems += text
            return instead
        }

        private fun skipUnknown(obj: JsonObject, known: Set<String>, prefix: String) {
            for (key in obj.keys - known) {
                val near = closest(key, known)
                warnings += "`$prefix${shown(key)}` means nothing in a layout file, so it was skipped." + near
            }
        }

        private fun label(element: JsonElement?, what: String, max: Int): String {
            val text = element.text()?.trim()
            return when {
                text.isNullOrEmpty() || text.length > max -> problem("$what must be 1-$max characters of text.", "")
                ThemePackCodec.hasHiddenCharacters(text) -> problem("$what must not contain control or text-direction characters.", "")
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
            skipUnknown(obj, setOf("areas", "moments"), "freeLift.")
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
                    out[moment] = areaSet(value, "`${prefix}moments.$key`")
                }
            }
            return out
        }

        private fun areaSet(element: JsonElement?, where: String): AreaSet {
            val obj = element as? JsonObject ?: return problem("$where must be an object of areas.", AreaSet())
            val rows = LinkedHashMap<LayoutArea, List<LayoutRow>>()
            var back: BackLayer? = null
            for ((key, value) in obj) {
                val area = LayoutArea.fromId(key)
                when {
                    key == LayoutArea.BACK -> back = backLayer(value, where)
                    area != null -> rows[area] = rows(area, value, "$where, `$key`")
                    key == DIAL -> problem("$where names `dial`, which isn't an area. The dial has its own `dial` part at the top of the file.", Unit)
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
            skipUnknown(obj, setOf("show", "dim"), "back.")
            val show = named(obj["show"], "$where, `back.show`", BackLayer.Show.values().map { it.id }, BackLayer.Show::fromId)
                ?: return BackLayer.DEFAULT
            val dim = if (obj["dim"] == null) 0 else obj["dim"].wholeNumber()?.takeIf { it in 0..100 }
                ?: problem("$where, `back.dim` must be a whole number from 0 (clear) to 100 (black).", 0)
            return BackLayer(show, dim)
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
                return listOf(LayoutRow(list.mapNotNull { single(area, it, where, "The top bar is one row, side by side.") }.map { listOf(it) }))
            }
            if (list.size > MAX_ROWS) problem("$where has ${list.size} rows; $MAX_ROWS is the most.", Unit)
            if (area == LayoutArea.LEFT || area == LayoutArea.RIGHT) {
                return list.mapNotNull { single(area, it, where, "Beside the dial there is only room for widgets under each other.") }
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
            val item = widget(element, where) ?: return null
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

        private fun widget(element: JsonElement, where: String): LayoutItem.Widget? {
            val obj = element as? JsonObject
            val id = (if (obj != null) obj["widget"] else element).text()
                ?: return problem("$where: each entry is a widget's name, `{ \"widget\": …, \"version\": … }` or `{ \"panel\": …, \"opens\": [ … ] }`.", null)
            if (id == DIAL) return problem("$where: the dial doesn't go in an area. It has its own `dial` part at the top of the file.", null)
            val widget = LayoutWidget.fromId(id) ?: return problem(
                "$where: there is no widget `${shown(id)}`." + closest(id, LayoutWidget.values().map { it.id }).ifEmpty {
                    " Check the name in docs/LAYOUTS.md. If it's a new widget, update swonal."
                }, null
            )
            if (obj == null) return LayoutItem.Widget(widget)
            skipUnknown(obj, setOf("widget", "version"), "$id: ")
            if (isAbsent(obj["version"])) return LayoutItem.Widget(widget)
            val version = named(obj["version"], "$where: the version of `$id`", widget.versions.map { it.id }, widget::version)
            return version?.let { LayoutItem.Widget(widget, it) }
        }

        private fun panel(area: LayoutArea, obj: JsonObject, where: String): LayoutItem? {
            skipUnknown(obj, setOf("panel", "opens"), "panel: ")
            if (area == LayoutArea.EDGES) return problem("$where: a panel's button can't go there.", null)
            val label = label(obj["panel"], "$where: a panel's name", MAX_LABEL_LENGTH)
            val list = obj["opens"] as? JsonArray
            if (list == null || list.isEmpty()) return problem("$where: the panel \"$label\" needs `opens`, a list of the widgets in it.", null)
            if (list.size > MAX_STACK) problem("$where: the panel \"$label\" opens ${list.size} widgets; $MAX_STACK is the most.", Unit)
            val opens = list.mapNotNull {
                if (it is JsonObject && "panel" in it) {
                    problem("$where: the panel \"$label\" holds another panel. Everything has to be one tap away.", null)
                } else {
                    widget(it, "$where, panel \"$label\"")?.let { item -> inPanel(item, where, label) }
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

    private const val DIAL = "dial"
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
