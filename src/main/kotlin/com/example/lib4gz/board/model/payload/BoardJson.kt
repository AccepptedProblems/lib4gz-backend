package com.example.lib4gz.board.model.payload

import com.example.lib4gz.board.model.entity.BoardColor
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonDeserializer

// The app's JSON reader is loose: it cuts 700.7 to 700, and takes "700" for a number, 1 for a text and 1 for
// the second colour. The board's request classes name these instead, field by field.

/** A JSON number written with no fraction and no exponent. */
class WholeNumber : JsonDeserializer<Int>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Int =
        if (p.hasToken(JsonToken.VALUE_NUMBER_INT)) p.intValue
        else ctxt.reportInputMismatch(this, "a whole number is needed")
}

/** A JSON string. */
class PlainText : JsonDeserializer<String>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): String =
        if (p.hasToken(JsonToken.VALUE_STRING)) p.text
        else ctxt.reportInputMismatch(this, "a text is needed")
}

/** The name of a colour, as `BoardColor` writes it. */
class ColorName : JsonDeserializer<BoardColor>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): BoardColor =
        BoardColor.entries.firstOrNull { p.hasToken(JsonToken.VALUE_STRING) && it.name == p.text }
            ?: ctxt.reportInputMismatch(this, "the name of a colour is needed")
}
