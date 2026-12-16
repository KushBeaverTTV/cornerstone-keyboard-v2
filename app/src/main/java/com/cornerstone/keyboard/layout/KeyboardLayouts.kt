package com.cornerstone.keyboard.layout

import com.cornerstone.keyboard.data.LanguageId
import com.cornerstone.keyboard.data.LayoutId

enum class KeyRole {
    LETTER,
    NUMBER,
    PUNCTUATION,
    SHIFT,
    BACKSPACE,
    SPACE,
    ENTER,
    SYMBOLS,
    ALPHA,
    SYMBOLS_MORE,
    EMOJI,
    LANGUAGE_SWITCH,
}

enum class KeyboardPage {
    ALPHA,
    SYMBOLS_1,
    SYMBOLS_2,
    NUMPAD,
    PHONE,
}

enum class ShiftState {
    OFF,
    ONCE,
    CAPS_LOCK,
}

enum class ImeActionKind(val label: String) {
    ENTER("↵"),
    GO("Go"),
    SEARCH("Search"),
    SEND("Send"),
    NEXT("Next"),
    DONE("Done"),
}

enum class FieldContext {
    NORMAL,
    URL,
    EMAIL,
    NUMBER,
    PHONE,
    PASSWORD,
}

data class KeySpec(
    val id: String,
    val label: String,
    val output: String = label,
    val shiftLabel: String = label.uppercase(),
    val shiftOutput: String = output.uppercase(),
    val hint: String? = null,
    val popups: List<String> = emptyList(),
    val weight: Float = 1f,
    val role: KeyRole = KeyRole.LETTER,
) {
    fun displayLabel(shiftState: ShiftState, page: KeyboardPage): String {
        if (page != KeyboardPage.ALPHA || role != KeyRole.LETTER) return label
        return if (shiftState == ShiftState.OFF) label else shiftLabel
    }

    fun resolvedOutput(shiftState: ShiftState, page: KeyboardPage): String {
        if (page != KeyboardPage.ALPHA || role != KeyRole.LETTER) return output
        return if (shiftState == ShiftState.OFF) output else shiftOutput
    }
}

data class KeyRow(
    val keys: List<KeySpec>,
    val horizontalInsetFraction: Float = 0f,
)

data class KeyboardLayout(
    val page: KeyboardPage,
    val rows: List<KeyRow>,
)

/**
 * Clean-room multi-language layout generator designed for phone clarity.
 * Supports English (QWERTY / Dvorak / Colemak), Spanish (ñ), French (AZERTY),
 * German (QWERTZ + umlauts), Portuguese, Italian, Russian (Cyrillic ЙЦУКЕН),
 * optional top number row, Symbols 1 & 2, Number/Phone pads, and URL/Email rows.
 */
object KeyboardLayouts {

    private val accentPopups: Map<String, List<String>> = mapOf(
        "a" to listOf("á", "à", "â", "ä", "ã", "å", "æ"),
        "c" to listOf("ç", "ć", "č"),
        "e" to listOf("é", "è", "ê", "ë", "ē"),
        "i" to listOf("í", "ì", "î", "ï", "ī"),
        "n" to listOf("ñ", "ń"),
        "o" to listOf("ó", "ò", "ô", "ö", "õ", "ø", "œ"),
        "s" to listOf("ß", "ś", "š"),
        "u" to listOf("ú", "ù", "û", "ü", "ū"),
        "y" to listOf("ÿ"),
        "z" to listOf("ž", "ź", "ż"),
        "е" to listOf("ё"),
        "ь" to listOf("ъ"),
    )

    private val numberRowKeys: List<KeySpec> = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        .map { d -> KeySpec(id = "num_$d", label = d, output = d, role = KeyRole.NUMBER) }

    fun build(
        layoutId: LayoutId,
        language: LanguageId = LanguageId.EN_US,
        multiLanguageEnabled: Boolean = false,
        page: KeyboardPage,
        showNumberRow: Boolean,
        fieldContext: FieldContext,
        imeAction: ImeActionKind,
    ): KeyboardLayout = when (page) {
        KeyboardPage.ALPHA -> buildAlpha(layoutId, language, multiLanguageEnabled, showNumberRow, fieldContext, imeAction)
        KeyboardPage.SYMBOLS_1 -> buildSymbols1(language, multiLanguageEnabled, imeAction)
        KeyboardPage.SYMBOLS_2 -> buildSymbols2(language, multiLanguageEnabled, imeAction)
        KeyboardPage.NUMPAD -> buildNumpad(imeAction)
        KeyboardPage.PHONE -> buildPhonePad(imeAction)
    }

    private fun alphaRowsFor(layoutId: LayoutId, language: LanguageId): Triple<List<String>, List<String>, List<String>> {
        if (language != LanguageId.EN_US) {
            return when (language) {
                LanguageId.ES -> Triple(
                    listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                    listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "ñ"),
                    listOf("z", "x", "c", "v", "b", "n", "m"),
                )
                LanguageId.FR -> Triple(
                    listOf("a", "z", "e", "r", "t", "y", "u", "i", "o", "p"),
                    listOf("q", "s", "d", "f", "g", "h", "j", "k", "l", "m"),
                    listOf("w", "x", "c", "v", "b", "n", "'"),
                )
                LanguageId.DE -> Triple(
                    listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p", "ü"),
                    listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "ö", "ä"),
                    listOf("y", "x", "c", "v", "b", "n", "m", "ß"),
                )
                LanguageId.PT -> Triple(
                    listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                    listOf("a", "s", "d", "f", "g", "h", "j", "k", "l", "ç"),
                    listOf("z", "x", "c", "v", "b", "n", "m"),
                )
                LanguageId.IT -> Triple(
                    listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                    listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
                    listOf("z", "x", "c", "v", "b", "n", "m"),
                )
                LanguageId.RU -> Triple(
                    listOf("й", "ц", "у", "к", "е", "н", "г", "ш", "щ", "з", "х"),
                    listOf("ф", "ы", "в", "а", "п", "р", "о", "л", "д", "ж", "э"),
                    listOf("я", "ч", "с", "м", "и", "т", "ь", "б", "ю"),
                )
                LanguageId.EN_US -> error("handled below")
            }
        }
        return when (layoutId) {
            LayoutId.QWERTY -> Triple(
                listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
                listOf("z", "x", "c", "v", "b", "n", "m"),
            )
            LayoutId.DVORAK -> Triple(
                listOf("'", ",", ".", "p", "y", "f", "g", "c", "r", "l"),
                listOf("a", "o", "e", "u", "i", "d", "h", "t", "n", "s"),
                listOf(";", "q", "j", "k", "x", "b", "m", "w", "v", "z"),
            )
            LayoutId.COLEMAK -> Triple(
                listOf("q", "w", "f", "p", "g", "j", "l", "u", "y", ";"),
                listOf("a", "r", "s", "t", "d", "h", "n", "e", "i", "o"),
                listOf("z", "x", "c", "v", "b", "k", "m"),
            )
        }
    }

    private fun buildAlpha(
        layoutId: LayoutId,
        language: LanguageId,
        multiLanguageEnabled: Boolean,
        showNumberRow: Boolean,
        fieldContext: FieldContext,
        imeAction: ImeActionKind,
    ): KeyboardLayout {
        val (r1, r2, r3) = alphaRowsFor(layoutId, language)

        val topDigits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        val row2Punct = listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/")
        val row3Punct = listOf("*", "\"", "'", ":", ";", "!", "?")

        val rows = buildList {
            if (showNumberRow) {
                add(KeyRow(numberRowKeys))
            }
            add(
                KeyRow(
                    r1.mapIndexed { idx, ch ->
                        val digitHint = if (!showNumberRow && idx < topDigits.size) topDigits[idx] else null
                        val popups = buildList {
                            if (digitHint != null) add(digitHint)
                            addAll(accentPopups[ch].orEmpty())
                        }
                        letterOrPunctKey(ch, hint = digitHint, popups = popups)
                    }
                )
            )
            add(
                KeyRow(
                    keys = r2.mapIndexed { idx, ch ->
                        val symHint = row2Punct.getOrNull(idx)
                        val popups = buildList {
                            if (symHint != null) add(symHint)
                            addAll(accentPopups[ch].orEmpty())
                        }
                        letterOrPunctKey(ch, hint = symHint, popups = popups)
                    },
                    horizontalInsetFraction = if (r2.size == 9) 0.045f else 0f,
                )
            )
            val shiftWeight = if (r3.size <= 7) 1.48f else 1.22f
            val bkspWeight = if (r3.size <= 7) 1.48f else 1.22f
            add(
                KeyRow(
                    buildList {
                        add(KeySpec(id = "shift", label = "⇧", output = "", weight = shiftWeight, role = KeyRole.SHIFT))
                        r3.forEachIndexed { idx, ch ->
                            val symHint = row3Punct.getOrNull(idx)
                            val popups = buildList {
                                if (symHint != null) add(symHint)
                                addAll(accentPopups[ch].orEmpty())
                            }
                            add(letterOrPunctKey(ch, hint = symHint, popups = popups))
                        }
                        add(KeySpec(id = "backspace", label = "⌫", output = "", weight = bkspWeight, role = KeyRole.BACKSPACE))
                    }
                )
            )
            add(
                buildBottomRow(
                    isAlpha = true,
                    language = language,
                    multiLanguageEnabled = multiLanguageEnabled,
                    fieldContext = fieldContext,
                    imeAction = imeAction,
                )
            )
        }
        return KeyboardLayout(KeyboardPage.ALPHA, rows)
    }

    private fun letterOrPunctKey(ch: String, hint: String?, popups: List<String>): KeySpec {
        val isLetter = ch.length == 1 && ch[0].isLetter()
        return KeySpec(
            id = "k_$ch",
            label = ch,
            output = ch,
            shiftLabel = if (isLetter) ch.uppercase() else ch,
            shiftOutput = if (isLetter) ch.uppercase() else ch,
            hint = hint,
            popups = popups,
            role = if (isLetter) KeyRole.LETTER else KeyRole.PUNCTUATION,
        )
    }

    private fun buildSymbols1(
        language: LanguageId,
        multiLanguageEnabled: Boolean,
        imeAction: ImeActionKind,
    ): KeyboardLayout {
        val row1 = KeyRow(numberRowKeys)
        val row2 = KeyRow(
            listOf("@", "#", "$", "_", "&", "-", "+", "(", ")", "/").map { s ->
                val popups = when (s) {
                    "$" -> listOf("€", "£", "¥", "¢", "₿")
                    "-" -> listOf("—", "–", "•")
                    "+" -> listOf("±", "×", "÷")
                    "(" -> listOf("[", "{", "<")
                    ")" -> listOf("]", "}", ">")
                    else -> emptyList()
                }
                KeySpec(id = "s1_$s", label = s, output = s, popups = popups, role = KeyRole.PUNCTUATION)
            }
        )
        val row3 = KeyRow(
            buildList {
                add(KeySpec(id = "sym_more", label = "=\\<", output = "", weight = 1.48f, role = KeyRole.SYMBOLS_MORE))
                listOf("*", "\"", "'", ":", ";", "!", "?").forEach { s ->
                    val popups = when (s) {
                        "!" -> listOf("¡", "‼")
                        "?" -> listOf("¿", "‽")
                        "\"" -> listOf("“", "”", "«", "»")
                        "'" -> listOf("‘", "’", "`")
                        else -> emptyList()
                    }
                    add(KeySpec(id = "s1_$s", label = s, output = s, popups = popups, role = KeyRole.PUNCTUATION))
                }
                add(KeySpec(id = "backspace", label = "⌫", output = "", weight = 1.48f, role = KeyRole.BACKSPACE))
            }
        )
        val row4 = buildBottomRow(false, language, multiLanguageEnabled, FieldContext.NORMAL, imeAction)
        return KeyboardLayout(KeyboardPage.SYMBOLS_1, listOf(row1, row2, row3, row4))
    }

    private fun buildSymbols2(
        language: LanguageId,
        multiLanguageEnabled: Boolean,
        imeAction: ImeActionKind,
    ): KeyboardLayout {
        val row1 = KeyRow(
            listOf("~", "`", "|", "•", "√", "π", "÷", "×", "§", "Δ").map {
                KeySpec(id = "s2_$it", label = it, output = it, role = KeyRole.PUNCTUATION)
            }
        )
        val row2 = KeyRow(
            listOf("£", "¢", "€", "¥", "^", "°", "=", "{", "}", "\\").map {
                KeySpec(id = "s2_$it", label = it, output = it, role = KeyRole.PUNCTUATION)
            }
        )
        val row3 = KeyRow(
            buildList {
                add(KeySpec(id = "sym_1", label = "123", output = "", weight = 1.48f, role = KeyRole.SYMBOLS))
                listOf("%", "©", "®", "™", "✓", "[", "]").forEach {
                    add(KeySpec(id = "s2_$it", label = it, output = it, role = KeyRole.PUNCTUATION))
                }
                add(KeySpec(id = "backspace", label = "⌫", output = "", weight = 1.48f, role = KeyRole.BACKSPACE))
            }
        )
        val row4 = buildBottomRow(false, language, multiLanguageEnabled, FieldContext.NORMAL, imeAction)
        return KeyboardLayout(KeyboardPage.SYMBOLS_2, listOf(row1, row2, row3, row4))
    }

    private fun buildNumpad(imeAction: ImeActionKind): KeyboardLayout {
        fun num(s: String, w: Float = 1f, role: KeyRole = KeyRole.NUMBER) =
            KeySpec(id = "np_$s", label = s, output = s, weight = w, role = role)

        return KeyboardLayout(
            page = KeyboardPage.NUMPAD,
            rows = listOf(
                KeyRow(listOf(num("1"), num("2"), num("3"), num("-", role = KeyRole.PUNCTUATION))),
                KeyRow(listOf(num("4"), num("5"), num("6"), num(" ", role = KeyRole.SPACE).copy(label = "␣"))),
                KeyRow(listOf(num("7"), num("8"), num("9"), KeySpec(id = "backspace", label = "⌫", output = "", role = KeyRole.BACKSPACE))),
                KeyRow(
                    listOf(
                        KeySpec(id = "alpha", label = "ABC", output = "", role = KeyRole.ALPHA),
                        num("0"),
                        num(".", role = KeyRole.PUNCTUATION),
                        KeySpec(id = "enter", label = imeAction.label, output = "\n", role = KeyRole.ENTER),
                    )
                ),
            ),
        )
    }

    private fun buildPhonePad(imeAction: ImeActionKind): KeyboardLayout {
        fun key(s: String, sub: String? = null, role: KeyRole = KeyRole.NUMBER) =
            KeySpec(id = "ph_$s", label = s, output = s, hint = sub, role = role)

        return KeyboardLayout(
            page = KeyboardPage.PHONE,
            rows = listOf(
                KeyRow(listOf(key("1"), key("2", "ABC"), key("3", "DEF"), key("-", role = KeyRole.PUNCTUATION))),
                KeyRow(listOf(key("4", "GHI"), key("5", "JKL"), key("6", "MNO"), key("(", role = KeyRole.PUNCTUATION, sub = ")").copy(popups = listOf(")")))),
                KeyRow(listOf(key("7", "PQRS"), key("8", "TUV"), key("9", "WXYZ"), KeySpec(id = "backspace", label = "⌫", output = "", role = KeyRole.BACKSPACE))),
                KeyRow(
                    listOf(
                        key("*", sub = ",", role = KeyRole.PUNCTUATION).copy(popups = listOf(",", ";")),
                        key("0", sub = "+").copy(popups = listOf("+")),
                        key("#", role = KeyRole.PUNCTUATION),
                        KeySpec(id = "enter", label = imeAction.label, output = "\n", role = KeyRole.ENTER),
                    )
                ),
            ),
        )
    }

    private fun buildBottomRow(
        isAlpha: Boolean,
        language: LanguageId,
        multiLanguageEnabled: Boolean,
        fieldContext: FieldContext,
        imeAction: ImeActionKind,
    ): KeyRow {
        val leftSwitch = if (isAlpha) {
            KeySpec(id = "symbols", label = "?123", output = "", weight = 1.42f, role = KeyRole.SYMBOLS)
        } else {
            KeySpec(id = "alpha", label = "ABC", output = "", weight = 1.42f, role = KeyRole.ALPHA)
        }

        val leftExtra = when {
            fieldContext == FieldContext.URL -> KeySpec(id = "slash", label = "/", output = "/", popups = listOf("://", "www.", "https://"), weight = 0.92f, role = KeyRole.PUNCTUATION)
            fieldContext == FieldContext.EMAIL -> KeySpec(id = "at", label = "@", output = "@", popups = listOf("@gmail.com", "@outlook.com", "@icloud.com"), weight = 0.92f, role = KeyRole.PUNCTUATION)
            multiLanguageEnabled -> KeySpec(id = "lang_switch", label = "🌐", output = "", weight = 0.92f, role = KeyRole.LANGUAGE_SWITCH)
            else -> KeySpec(id = "emoji", label = "☺", output = "", weight = 0.92f, role = KeyRole.EMOJI)
        }

        val commaOrDomain = when (fieldContext) {
            FieldContext.URL -> KeySpec(id = "dotcom", label = ".com", output = ".com", popups = listOf(".org", ".net", ".io", ".ai", ".dev"), weight = 1.08f, role = KeyRole.PUNCTUATION)
            else -> KeySpec(id = "comma", label = ",", output = ",", popups = listOf("'", "\"", ";", ":"), weight = 0.96f, role = KeyRole.PUNCTUATION)
        }

        val periodKey = KeySpec(
            id = "period",
            label = ".",
            output = ".",
            hint = null,
            popups = listOf("?", "!", ",", "'", "\"", ":", ";", "-", "/", "@", "..."),
            weight = 0.96f,
            role = KeyRole.PUNCTUATION,
        )

        val spaceWeight = if (fieldContext == FieldContext.URL) 3.85f else 4.05f
        val spaceKey = KeySpec(id = "space", label = language.spaceLabel, output = " ", weight = spaceWeight, role = KeyRole.SPACE)
        val enterKey = KeySpec(id = "enter", label = imeAction.label, output = "\n", weight = 1.56f, role = KeyRole.ENTER)

        return KeyRow(listOf(leftSwitch, leftExtra, commaOrDomain, spaceKey, periodKey, enterKey))
    }
}
