package dev.questmac.core

/** Android key codes to Mac virtual key codes, by position on a US keyboard. */
object MacKeys {
    private val map: Map<Int, Int> = buildMap {
        // KEYCODE_A..Z = 29..54
        intArrayOf(0, 11, 8, 2, 14, 3, 5, 4, 34, 38, 40, 37, 46, 45, 31, 35, 12, 15, 1, 17, 32, 9, 13, 7, 16, 6).forEachIndexed { i, m -> put(29 + i, m) }
        // KEYCODE_0..9 = 7..16
        intArrayOf(29, 18, 19, 20, 21, 23, 22, 26, 28, 25).forEachIndexed { i, m -> put(7 + i, m) }
        // KEYCODE_F1..F12 = 131..142
        intArrayOf(122, 120, 99, 118, 96, 97, 98, 100, 101, 109, 103, 111).forEachIndexed { i, m -> put(131 + i, m) }
        // KEYCODE_NUMPAD_0..9 = 144..153
        intArrayOf(82, 83, 84, 85, 86, 87, 88, 89, 91, 92).forEachIndexed { i, m -> put(144 + i, m) }
        putAll(mapOf(
            19 to 126, 20 to 125, 21 to 123, 22 to 124, // arrows: up, down, left, right
            55 to 43, 56 to 47, 61 to 48, 62 to 49, 66 to 36, 67 to 51, 68 to 50, 69 to 27, 70 to 24, // , . tab space return delete ` - =
            71 to 33, 72 to 30, 73 to 42, 74 to 41, 75 to 39, 76 to 44, 111 to 53, 112 to 117, // [ ] \ ; ' / esc forward-delete
            59 to 56, 60 to 60, 113 to 59, 114 to 62, 57 to 58, 58 to 61, 117 to 55, 118 to 54, 115 to 57, // shift, control, option, command, caps lock
            92 to 116, 93 to 121, 122 to 115, 123 to 119, // page up, page down, home, end
            154 to 75, 155 to 67, 156 to 78, 157 to 69, 158 to 65, 160 to 76, 161 to 81, // number pad: / * - + . enter =
        ))
    }

    fun fromAndroid(keyCode: Int): Int? = map[keyCode]
    val all: Collection<Int> get() = map.values
}
