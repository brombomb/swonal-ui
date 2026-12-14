package com.swonal.kiosk.ui.history

/**
 * The front and back figures of the Summary body map, ported verbatim from the web History page's
 * muscle map (`packages/server-app/src/client/src/components/MuscleRecoveryMap.tsx`): the same
 * viewBox, outline, neutral anatomy, per-muscle SVG paths and muscle names (the names the catalog's
 * muscle profiles use). A figure's muscles and neutral anatomy are drawn once as given and once
 * mirrored (the web map's `translate(240 0) scale(-1 1)`, x -> [MIRROR_X] - x); the outline is drawn
 * once. Keep this in step with the web map: BodyMapPathsTest compares the two.
 */
internal object BodyMapPaths {

    /** The web map's viewBox, `38 12 164 309`: left edge. */
    const val VIEW_LEFT = 38f

    /** The viewBox's top edge. */
    const val VIEW_TOP = 12f

    /** The viewBox's width. */
    const val VIEW_WIDTH = 164f

    /** The viewBox's height. */
    const val VIEW_HEIGHT = 309f

    /** The mirrored copy is drawn with x -> [MIRROR_X] - x. */
    const val MIRROR_X = 240f

    /** One muscle's surfaces on the figure's left half (the right half is their mirror). */
    class Region(val muscle: String, paths: List<String>) {
        /** A copy, so the shared table can't be changed through the caller's list. */
        val paths: List<String> = paths.toList()
    }

    /** A figure: its muscles, and the neutral anatomy that is drawn in the muscle tone but never shaded. */
    class Figure(val label: String, regions: List<Region>, neutral: List<String>) {
        val regions: List<Region> = regions.toList()
        val neutral: List<String> = neutral.toList()
    }

    /** The body silhouette (head, then body), the same for both figures and not mirrored. */
    val OUTLINE: List<String> = listOf(
        "M104 43 C99 42 99 35 101 33 L103 35 C101 19 112 13 120 13 C128 13 139 19 137 35 L139 33 C141 35 141 42 136 43 Q135 53 128 59 L128 64 112 64 112 59 Q105 53 104 43Z",
        "M109 57 C109 64 98 66 87 67 C75 68 71 77 67 90 L63 104 C61 112 57 126 56 134 C50 149 47 164 46 174 L42 183 42 194 Q44 198 47 192 L49 186 49 197 Q51 200 53 195 L55 188 56 194 Q58 196 60 191 L63 181 62 176 C66 165 71 151 73 139 L82 120 88 103 Q88 121 86 140 C83 148 81 156 81 169 C79 187 83 208 87 227 Q91 235 89 242 C84 254 84 273 86 285 L84 300 79 308 Q76 313 84 314 L98 313 Q103 312 103 306 L104 291 C107 278 111 265 111 253 L110 241 Q115 229 116 215 L120 182 L124 215 Q125 229 130 241 L129 253 C129 265 133 278 136 291 L137 306 Q137 312 142 313 L156 314 Q164 313 161 308 L156 300 154 285 C156 273 156 254 151 242 Q149 235 153 227 C157 208 161 187 159 169 C159 156 157 148 154 140 Q152 121 152 103 L158 120 167 139 C169 151 174 165 178 176 L177 181 180 191 Q182 196 184 194 L185 188 187 195 Q189 200 191 197 L191 186 193 192 Q196 198 198 194 L198 183 194 174 C193 164 190 149 184 134 C183 126 179 112 177 104 L173 90 C169 77 165 68 153 67 C142 66 131 64 131 57Z"
    )

    val FRONT = Figure("Front", listOf(
        Region("Front delts", listOf(
            "M101 68 C91 64 82 66 76 72 C70 78 68 87 67 94 C75 92 78 83 84 79 C89 76 96 75 101 68Z"
        )),
        Region("Side delts", listOf(
            "M86 80 C78 83 75 93 70 98 C75 102 81 99 85 93 L94 81Z"
        )),
        Region("Pecs", listOf(
            "M116 75 C108 72 100 74 94 79 L86 92 C91 95 105 98 116 96Z",
            "M116 97 C102 99 93 95 87 94 Q90 103 99 106 Q108 110 116 105Z"
        )),
        Region("Biceps", listOf(
            "M78 99 Q83 92 87 95 C85 107 80 121 75 130 Q69 137 66 131 C64 122 71 108 78 99Z",
            "M69 101 Q74 98 77 98 C69 107 64 122 65 131 Q60 132 60 126Z"
        )),
        Region("Forearms", listOf(
            "M60 134 Q65 137 69 135 C65 145 58 159 54 171 L49 171 Q50 153 60 134Z",
            "M70 136 L74 131 C72 144 65 164 56 175 L55 172 C61 159 66 147 70 136Z"
        )),
        Region("Abs", listOf(
            "M102 108 Q108 111 117 108 L117 119 Q111 120 102 117Z",
            "M102 119 Q110 122 117 121 L117 131 Q108 132 102 128Z",
            "M102 130 Q108 134 117 133 L117 145 Q109 145 103 142Z",
            "M103 144 Q109 147 117 147 L118 163 Q108 160 105 155Z"
        )),
        Region("Obliques", listOf(
            "M91 101 Q97 106 101 109 L101 143 Q101 153 105 159 Q95 157 88 150 L89 126Z",
            "M93 105 L99 109 L93 112Z"
        )),
        Region("Hip abductors", listOf(
            "M89 149 Q95 150 99 157 Q91 158 86 172 Q83 166 89 149Z"
        )),
        Region("Quads", listOf(
            "M100 161 C106 163 112 169 115 174 C110 184 108 201 106 219 L101 235 Q95 235 95 226 C91 205 93 176 100 161Z",
            "M90 155 Q96 155 99 160 C90 176 89 207 94 226 L94 233 C85 225 82 199 84 176 Q85 163 90 155Z",
            "M93 158 C97 174 103 182 109 190 L107 197 C100 187 95 175 92 165Z"
        )),
        Region("Adductors", listOf(
            "M115 179 C117 191 116 212 112 229 Q110 237 103 236 L107 220 Q110 194 115 179Z"
        ))
    ), listOf(
        "M95 244 Q101 239 108 244 C111 251 105 262 104 269 L98 296 L93 300 Q95 278 95 264Z",
        "M93 243 Q96 245 94 254 Q93 269 89 294 L87 297 Q87 283 89 266Z"
    ))

    val BACK = Figure("Back", listOf(
        Region("Rear delts", listOf(
            "M101 68 C93 65 82 67 76 72 C71 77 68 86 67 94 Q75 99 84 90 L96 76Z"
        )),
        Region("Rotator cuff", listOf(
            "M84 91 L100 73 Q99 84 92 93 Q85 101 76 99Z"
        )),
        Region("Upper traps", listOf(
            "M114 62 Q117 65 117 71 L117 111 C112 103 108 93 101 87 L92 79 Q106 69 114 62Z"
        )),
        Region("Mid back", listOf(
            "M98 83 Q104 85 109 92 Q106 100 98 99 L88 101 Q94 92 98 83Z"
        )),
        Region("Lats", listOf(
            "M88 103 Q100 104 109 96 Q112 109 116 117 L116 143 Q104 140 96 132 Q89 124 88 103Z"
        )),
        Region("Spinal erectors", listOf(
            "M116 120 L119 124 L119 149 L112 147 Q114 134 116 120Z"
        )),
        Region("Triceps", listOf(
            "M84 95 Q87 98 87 106 C85 117 78 131 73 137 Q68 137 69 131 Q73 113 84 95Z",
            "M67 99 Q75 101 80 97 Q73 108 68 129 Q64 136 61 132 C60 122 63 112 67 99Z"
        )),
        Region("Forearms", listOf(
            "M61 135 Q67 140 72 138 C67 151 61 164 54 173 L49 171 Q52 148 61 135Z",
            "M72 140 Q70 156 56 178 L54 175 Q65 153 72 140Z"
        )),
        Region("Hip abductors", listOf(
            "M89 140 Q94 141 99 146 Q90 151 87 165 Q83 158 89 140Z"
        )),
        Region("Glutes", listOf(
            "M90 143 Q101 143 115 150 L118 163 Q116 173 107 177 Q96 178 87 169 Q85 157 90 143Z"
        )),
        Region("Hamstrings", listOf(
            "M88 172 Q95 179 101 178 Q96 190 97 209 L99 232 Q91 231 89 222 Q83 190 88 172Z",
            "M104 178 Q112 177 116 171 C118 184 115 203 113 218 Q110 231 103 235 Q100 225 100 213 C98 199 100 185 104 178Z"
        )),
        Region("Calves", listOf(
            "M93 238 Q98 239 101 248 Q105 258 101 270 L95 284 Q92 278 91 271 Q87 254 93 238Z",
            "M104 240 Q108 239 110 244 Q111 257 106 271 L100 279 Q105 261 103 250Z",
            "M95 284 L101 281 L98 299 L92 302Z"
        ))
    ), emptyList())

    /** Front, then back: the order they're drawn, left to right. */
    val FIGURES: List<Figure> = listOf(FRONT, BACK)

    /** Every muscle the map can shade. */
    val MUSCLES: Set<String> = FIGURES.flatMap { f -> f.regions.map { it.muscle } }.toSet()
}
