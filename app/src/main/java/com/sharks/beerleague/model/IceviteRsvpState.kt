package com.sharks.beerleague.model

/**
 * A player's RSVP for an icevite game. [code] matches the value icevite uses on its
 * `<button name="response">` controls and the container's `data-response-value` attribute.
 */
enum class IceviteRsvpState(val code: String, val label: String) {
    IN("Y", "In"),
    MAYBE("M", "Maybe"),
    OUT("N", "Out"),
    NONE("-", "No response"),
    UNKNOWN("", "—");

    companion object {
        fun fromCode(code: String?): IceviteRsvpState =
            entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}
