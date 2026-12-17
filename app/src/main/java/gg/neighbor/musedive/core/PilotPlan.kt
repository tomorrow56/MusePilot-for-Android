package gg.neighbor.musedive.core

data class PilotPlan(val steps: List<Step>) {
    enum class Direction(val wire: String) {
        DOWN("down"),
        UP("up"),
    }

    sealed class Step {
        data object Home : Step()
        data class Open(val names: List<String>) : Step()
        data class Tap(val labels: List<String>) : Step()
        data class See(val labels: List<String>) : Step()
        data object Back : Step()
        data class Scroll(val direction: Direction) : Step()
        data class Wait(val seconds: Double) : Step()
        data class Type(val text: String) : Step()
        data object Enter : Step()
    }

    companion object {
        const val MAX_STEPS = 16
    }
}

object PlanText {
    enum class Reason(val code: String) {
        EMPTY("empty"),
        MISSING_HEADER("missingHeader"),
        UNSUPPORTED_VERSION("unsupportedVersion"),
        MISSING_END("missingEnd"),
        TEXT_AFTER_END("textAfterEnd"),
        UNKNOWN_VERB("unknownVerb"),
        MISSING_ARGUMENT("missingArgument"),
        UNEXPECTED_ARGUMENT("unexpectedArgument"),
        TOO_MANY_STEPS("tooManySteps"),
        LABEL_LENGTH("labelLength"),
        TOO_MANY_ALTERNATIVES("tooManyAlternatives"),
        BAD_NUMBER("badNumber"),
        NOT_TYPEABLE("notTypeable"),
    }

    class ParseException(val line: Int, val reason: Reason) :
        Exception("Plan parse error at line $line: ${reason.code}")

    private const val HEADER_WORD = "advpilot"
    private const val END_WORD = "end"
    private const val VERSION = "1"
    private const val CODE_FENCE = "```"
    private const val MAX_ALTERNATIVES = 4
    private const val MAX_LABEL_LENGTH = 40
    private const val MAX_TYPED_LENGTH = 200
    private const val MIN_WAIT = 0.2
    private const val MAX_WAIT = 5.0

    private data class Line(val number: Int, val word: String, val argument: String)

    fun parse(text: String): PilotPlan {
        val lines = planLines(text)
        val header = lines.firstOrNull() ?: throw ParseException(0, Reason.EMPTY)
        if (header.word != HEADER_WORD) throw ParseException(header.number, Reason.MISSING_HEADER)
        if (header.argument != VERSION) throw ParseException(header.number, Reason.UNSUPPORTED_VERSION)

        val steps = mutableListOf<PilotPlan.Step>()
        var ended = false
        for (line in lines.drop(1)) {
            if (ended) throw ParseException(line.number, Reason.TEXT_AFTER_END)
            if (line.word == END_WORD) {
                if (line.argument.isNotEmpty()) throw ParseException(line.number, Reason.UNEXPECTED_ARGUMENT)
                ended = true
            } else {
                steps.add(parseStep(line))
            }
        }
        if (!ended) throw ParseException(0, Reason.MISSING_END)
        if (steps.isEmpty()) throw ParseException(0, Reason.EMPTY)
        if (steps.size > PilotPlan.MAX_STEPS) throw ParseException(0, Reason.TOO_MANY_STEPS)
        return PilotPlan(steps)
    }

    fun render(plan: PilotPlan): String = canonicalLines(plan).joinToString("\n")

    fun oneLine(plan: PilotPlan): String = canonicalLines(plan).joinToString("; ")

    private fun planLines(text: String): List<Line> {
        val rawPieces = text.split('\n', '\r', ';')
        val out = mutableListOf<Line>()
        var num = 0
        for (piece in rawPieces) {
            val cleaned = stripStepNumber(piece.trim())
            if (cleaned.isEmpty() || cleaned.startsWith(CODE_FENCE)) continue
            num += 1
            val gap = cleaned.indexOfFirst { it.isWhitespace() }
            val wordRaw = if (gap < 0) cleaned else cleaned.substring(0, gap)
            val arg = if (gap < 0) "" else cleaned.substring(gap).trim()
            out.add(Line(num, asciiKeyword(wordRaw), arg))
        }
        return out
    }

    private fun stripStepNumber(line: String): String {
        var i = 0
        while (i < line.length && i < 2 && line[i] in '0'..'9') i++
        if (i == 0) return line
        var j = i
        if (j < line.length && line[j] in charArrayOf('.', ')', ':')) j++
        var k = j
        while (k < line.length && line[k].isWhitespace()) k++
        if (k > j && k < line.length && (line[k] in 'a'..'z' || line[k] in 'A'..'Z')) {
            return line.substring(k)
        }
        return line
    }

    private fun asciiKeyword(word: String): String =
        if (word.all { it.code < 128 }) word.lowercase() else word

    private fun parseStep(line: Line): PilotPlan.Step = when (line.word) {
        "home" -> withoutArg(PilotPlan.Step.Home, line)
        "back" -> withoutArg(PilotPlan.Step.Back, line)
        "enter" -> withoutArg(PilotPlan.Step.Enter, line)
        "open" -> PilotPlan.Step.Open(parseAlternatives(line))
        "tap" -> PilotPlan.Step.Tap(parseAlternatives(line))
        "see" -> PilotPlan.Step.See(parseAlternatives(line))
        "scroll" -> PilotPlan.Step.Scroll(parseDirection(line))
        "wait" -> PilotPlan.Step.Wait(parseSeconds(line))
        "type" -> PilotPlan.Step.Type(parseTypedText(line))
        else -> throw ParseException(line.number, Reason.UNKNOWN_VERB)
    }

    private fun withoutArg(step: PilotPlan.Step, line: Line): PilotPlan.Step {
        if (line.argument.isNotEmpty()) throw ParseException(line.number, Reason.UNEXPECTED_ARGUMENT)
        return step
    }

    private fun parseAlternatives(line: Line): List<String> {
        if (line.argument.isEmpty()) throw ParseException(line.number, Reason.MISSING_ARGUMENT)
        val labels = line.argument.split('|').map { unquote(it.trim()) }
        if (labels.size > MAX_ALTERNATIVES) throw ParseException(line.number, Reason.TOO_MANY_ALTERNATIVES)
        if (labels.any { it.isEmpty() || it.length > MAX_LABEL_LENGTH }) {
            throw ParseException(line.number, Reason.LABEL_LENGTH)
        }
        return labels
    }

    private fun unquote(label: String): String =
        if (label.length >= 2 && label.startsWith("\"") && label.endsWith("\"")) {
            label.substring(1, label.length - 1)
        } else {
            label
        }

    private fun parseDirection(line: Line): PilotPlan.Direction = when (asciiKeyword(line.argument)) {
        "down" -> PilotPlan.Direction.DOWN
        "up" -> PilotPlan.Direction.UP
        else -> throw ParseException(line.number, Reason.MISSING_ARGUMENT)
    }

    private fun parseSeconds(line: Line): Double {
        if (line.argument.isEmpty()) throw ParseException(line.number, Reason.MISSING_ARGUMENT)
        val parts = line.argument.split('.')
        val plainDecimal = parts.size <= 2 && parts.all { p -> p.isNotEmpty() && p.all { it in '0'..'9' } }
        val value = if (plainDecimal) line.argument.toDoubleOrNull() else null
        if (value == null || value < MIN_WAIT || value > MAX_WAIT) {
            throw ParseException(line.number, Reason.BAD_NUMBER)
        }
        return value
    }

    private fun parseTypedText(line: Line): String {
        if (line.argument.isEmpty()) throw ParseException(line.number, Reason.MISSING_ARGUMENT)
        val value = unquote(line.argument)
        if (value.isEmpty() || value.length > MAX_TYPED_LENGTH || value.any { it.code < 0x20 || it.code == 0x7F }) {
            throw ParseException(line.number, Reason.NOT_TYPEABLE)
        }
        return value
    }

    private fun canonicalLines(plan: PilotPlan): List<String> =
        listOf("ADVPILOT 1") + plan.steps.map { step ->
            when (step) {
                PilotPlan.Step.Home -> "HOME"
                PilotPlan.Step.Back -> "BACK"
                PilotPlan.Step.Enter -> "ENTER"
                is PilotPlan.Step.Open -> "OPEN ${step.names.joinToString(" | ")}"
                is PilotPlan.Step.Tap -> "TAP ${step.labels.joinToString(" | ")}"
                is PilotPlan.Step.See -> "SEE ${step.labels.joinToString(" | ")}"
                is PilotPlan.Step.Scroll -> "SCROLL ${step.direction.wire.uppercase()}"
                is PilotPlan.Step.Wait -> {
                    val s = step.seconds.toString().removeSuffix(".0")
                    "WAIT $s"
                }
                is PilotPlan.Step.Type -> "TYPE \"${step.text}\""
            }
        } + listOf("END")
}
