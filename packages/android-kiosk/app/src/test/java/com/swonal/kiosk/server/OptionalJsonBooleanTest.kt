package com.swonal.kiosk.server

import com.swonal.kiosk.model.SwonalJson
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The coach ask's `barTotal` takes what server-app's `z.boolean().optional()` takes (CodeRabbit #380): absent, null,
 * true or false. Anything else is a 400 (IllegalArgumentException, which the router answers with one), never read as
 * per arm or as a bar total.
 */
class OptionalJsonBooleanTest {

    private fun body(json: String) = SwonalJson.parseToJsonElement(json).jsonObject

    @Test
    fun `absent, null, true and false`() {
        assertNull(optionalJsonBoolean(body("{}"), "barTotal"))
        assertNull(optionalJsonBoolean(body("""{"barTotal":null}"""), "barTotal"))
        assertEquals(true, optionalJsonBoolean(body("""{"barTotal":true}"""), "barTotal"))
        assertEquals(false, optionalJsonBoolean(body("""{"barTotal":false}"""), "barTotal"))
    }

    @Test
    fun `anything else is refused`() {
        for (bad in listOf("\"true\"", "\"false\"", "1", "0", "\"yes\"", "{}", "[]", "[true]")) {
            val e = assertThrows<IllegalArgumentException>("$bad was taken") {
                optionalJsonBoolean(body("""{"barTotal":$bad}"""), "barTotal")
            }
            assertEquals("barTotal must be true or false", e.message)
        }
    }
}
