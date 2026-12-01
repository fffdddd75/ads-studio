package com.adsstudio

import java.util.Locale

/**
 * Промпты и разбор ответа для выбора клипов локальной LLM.
 *
 * Маленькая 0.5B-модель плохо рассуждает, поэтому мы не просим её «понять видео».
 * Мы даём ей уже отобранные кандидаты с признаками (смысл, звук, движение)
 * и просим только расставить номера. Если ответ кривой — работает эвристика.
 *
 * В 0.5.9 работают два агента:
 * - критик задаёт до 15 конкретных вопросов по содержанию фрагментов;
 * - редактор отвечает на них, а потом выбирает номера.
 * Вопросы не шаблонные: в промпте есть примеры «плохо/хорошо» и требование
 * цепляться за имена, даты, цифры и конкретные события из текста.
 */
object LlmClipSelector {

    private const val MAX_QUESTIONS = 15

    /** Обычный одношаговый промпт — запасной вариант. */
    fun prompt(
        candidates: List<SuggestedClip>,
        maxClips: Int,
        hints: Map<Int, String> = emptyMap()
    ): String {
        val count = minOf(maxClips, candidates.size)
        return """
            <|endoftext|><|im_start|>system
            Ты — редактор вирусных видео. Ты выбираешь самые интересные законченные моменты.
            Главное — смысл текста: конкретный случай, конфликт, неожиданный поворот, сильное мнение, полезный совет, эмоция.
            Скучно и не выбирай: приветствие, «в этом видео», представление, реклама, подписка, вода, пустое перечисление.
            Выбирай законченную историю: завязка и развязка. Если есть «секрет», «сейчас расскажу», «и тут»,
            но нет «оказалось», «в итоге», «вот почему» или финала — это обрывок, не выбирай его.
            Подсказки: [движение 0.8] — действие; [склейки 2] — смена планов; [звук 0.7] — громкая речь.
            Фрагменты могут быть длиной до 4 минут: смотри начало, середину и конец.
            Верни только номера через запятую, от лучшего к худшему. Без объяснений.
            Пример формата: ВЫБОР: 3, 5, 1, 2, 4
            <|im_end|>
            <|im_start|>user
            Выбери $count самых интересных фрагментов. Сначала смысл, потом движение и звук.
            ${candidateList(candidates, hints)}
            <|im_end|>
            <|im_start|>assistant
        """.trimIndent() + "ВЫБОР:"
    }

    /**
     * Первый агент: критик смотрит фрагменты и задаёт до 15 вопросов
     * именно по их содержанию. Никаких шаблонных «есть ли конфликт».
     */
    fun criticPrompt(candidates: List<SuggestedClip>): String {
        return """
            <|endoftext|><|im_start|>system
            Ты — строгий критик видео. Ты не выбираешь клипы, а задаёшь до 15 конкретных вопросов по содержанию фрагментов.
            Не пиши шаблоны вроде «есть ли конфликт?», «закончена ли история?», «есть ли действие в кадре?».
            Спрашивай про конкретных людей, даты, причины, последствия, цифры, цитаты и детали, которые есть в тексте.
            Плохо: «Есть ли конфликт?»
            Хорошо: «Во фрагменте 3 мужчина говорит про аварию 21 июня 2020 — кто был за рулём и почему машина оказалась на встречке?»
            Хорошо: «Во фрагменте 5 он называет сумму 2 миллиона — кому и за что её выплатили?»
            По каждому фрагменту задай хотя бы один вопрос, всего до 15.
            Каждый вопрос начинай с номера фрагмента: «3) ...».
            Не копируй примеры: бери имена, даты, цифры и события из самих фрагментов.
            Если в тексте не хватает деталей, спроси, что именно осталось непонятным.
            Верни только вопросы, каждый с новой строки. Без ответов и пояснений.
            <|im_end|>
            <|im_start|>user
            Фрагменты:
            ${candidateList(candidates, emptyMap(), 280)}
            <|im_end|>
            <|im_start|>assistant
        """.trimIndent()
    }

    /**
     * Второй агент: отвечает на вопросы критика по тексту фрагментов.
     * Пока не выбирает — сначала разговор, потом выбор.
     */
    fun editorAnswerPrompt(
        candidates: List<SuggestedClip>,
        questions: String
    ): String {
        val checklist = questions.ifBlank {
            "Критик не задал вопросов."
        }.take(2800)
        return """
            <|endoftext|><|im_start|>system
            Ты — редактор видео. Ответь на вопросы критика по содержанию фрагментов.
            Кратко, 1–2 предложения на вопрос. Опирайся только на текст фрагментов.
            Если ответа в тексте нет — напиши «в тексте нет».
            Не выбирай клипы, пока просто ответь.
            <|im_end|>
            <|im_start|>user
            Фрагменты:
            ${candidateList(candidates, emptyMap(), 260)}

            Вопросы критика:
            $checklist

            Формат:
            ОТВЕТЫ:
            1. ...
            2. ...
            <|im_end|>
            <|im_start|>assistant
        """.trimIndent() + "ОТВЕТЫ:"
    }

    /**
     * Второй агент выбирает после разговора: видит вопросы критика,
     * свои ответы и список фрагментов.
     */
    fun editorChoicePrompt(
        candidates: List<SuggestedClip>,
        maxClips: Int,
        questions: String,
        answers: String
    ): String {
        val count = minOf(maxClips, candidates.size)
        val checklist = questions.take(2200)
        val replies = answers.take(1800)
        return """
            <|endoftext|><|im_start|>system
            Ты — редактор вирусных видео. Ниже вопросы критика и твои ответы.
            Выбери $count лучших законченных фрагментов.
            Главное — конкретное событие, конфликт, неожиданность, польза или эмоция.
            Не выбирай приветствие, «в этом видео», рекламу, подписку и воду.
            Выбирай только законченную историю: завязка + развязка. Обрывок без финала не выбирай.
            Подсказки: [движение 0.8] — действие; [склейки 2] — смена планов; [звук 0.7] — громкая речь.
            Фрагменты могут быть длиной до 4 минут: смотри начало, середину и конец.
            <|im_end|>
            <|im_start|>user
            Фрагменты:
            ${candidateList(candidates, emptyMap(), 140)}

            Вопросы критика:
            $checklist

            Ответы редактора:
            $replies

            Верни ТОЛЬКО номера через запятую, от лучшего к худшему. Без слов и объяснений.
            Формат: ВЫБОР: 3, 5, 1, 2, 4
            <|im_end|>
            <|im_start|>assistant
        """.trimIndent() + "ВЫБОР:"
    }

    /** Третий шаг: критик проверяет выбор редактора и при необходимости меняет номера. */
    fun criticReviewPrompt(
        candidates: List<SuggestedClip>,
        maxClips: Int,
        questions: String,
        answers: String,
        selection: String
    ): String {
        val count = minOf(maxClips, candidates.size)
        return """
            <|endoftext|><|im_start|>system
            Ты — строгий критик. Проверь выбор редактора.
            Найди выбранные фрагменты, где нет конкретного события, нет развязки или нет ответа
            на важный вопрос. Замени их на более законченные фрагменты. Скучное не добавляй.
            Верни только исправленный список из $count номеров.
            Формат: ВЫБОР: 3, 5, 1, 2, 4
            <|im_end|>
            <|im_start|>user
            Вопросы:
            ${questions.take(900)}

            Ответы редактора:
            ${answers.take(900)}

            Выбор редактора:
            ${selection.take(350)}

            Фрагменты:
            ${candidateList(candidates, emptyMap(), 140)}
            <|im_end|>
            <|im_start|>assistant
        """.trimIndent() + "ВЫБОР:"
    }

    /** Короткий запрос-запасной вариант: меньше контекста, жёсткий формат ответа. */
    fun compactPrompt(candidates: List<SuggestedClip>, maxClips: Int): String {
        val count = minOf(maxClips, candidates.size)
        return """
            <|endoftext|><|im_start|>system
            Ты выбираешь лучшие законченные фрагменты. Верни только номера через запятую.
            <|im_end|>
            <|im_start|>user
            ${candidateList(candidates, emptyMap())}

            Выбери $count номеров. Формат: ВЫБОР: 3, 5, 1, 2, 4
            <|im_end|>
            <|im_start|>assistant
        """.trimIndent() + "ВЫБОР:"
    }

    /** Если критик выдал шаблон, собираем вопросы из реальных деталей кандидатов. */
    fun fallbackQuestions(candidates: List<SuggestedClip>): String {
        return candidates.mapIndexed { index, clip ->
            val detail = clip.text.replace(Regex("\\s+"), " ").trim().take(90)
            "${index + 1}. Во фрагменте ${index + 1} говорится: «$detail». " +
                "Что именно произошло в этом моменте и чем он закончился?"
        }.joinToString("\n")
    }

    /** Оставляет не больше 15 непустых строк вопросов и убирает явные шаблоны. */
    fun limitQuestions(text: String, candidates: List<SuggestedClip>): String {
        val lines = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.startsWith("<|") }
            .filter { it.any { ch -> ch.isDigit() } || it.contains("?") }
            .toList()

        val templates = listOf(
            "есть ли конфликт",
            "закончена ли история",
            "есть ли действие",
            "есть ли конкретное событие",
            "интересен ли",
            "есть ли эмоция",
            "есть ли польза"
        )
        val specific = lines.filterNot { line ->
            val lower = line.lowercase()
            templates.any { lower.contains(it) }
        }
        val chosen = specific
        val result = chosen
            .filter { it.length >= 20 }
            .distinct()
            .take(MAX_QUESTIONS)
            .joinToString("\n")
        return result.ifBlank { fallbackQuestions(candidates) }
    }

    fun parse(response: String, candidateCount: Int, maxClips: Int): List<Int> {
        val lower = response.lowercase()
        val answerIndex = lower.lastIndexOf("ответ")
        val answer = if (answerIndex >= 0 && answerIndex + 6 <= response.length) {
            response.substring(answerIndex + 6)
        } else {
            response
        }

        // Убираем нумерацию списка («1. ...», «2) ...»), чтобы не спутать её с выбором.
        val cleaned = answer.lineSequence()
            .joinToString("\n") { line -> line.replace(Regex("^\\s*\\d+[.)]\\s*"), "") }

        return numbers(cleaned, candidateCount, maxClips)
    }

    /**
     * Разбор ответа редактора. Сначала ищем строку «ВЫБОР: ...».
     * Если её нет — берём номера, помеченные как СИЛЬНЫЙ.
     */
    fun parseEditorChoice(response: String, candidateCount: Int, maxClips: Int): List<Int> {
        val keyword = Regex(
            "(?i)(?:выбор|ответ|итог|номера|лучшие)\\s*[:\\-—]?\\s*([\\d\\s,;.]+)"
        ).findAll(response).lastOrNull()
        if (keyword != null) {
            val choice = numbers(
                keyword.groupValues.getOrElse(1) { "" },
                candidateCount,
                maxClips
            )
            if (choice.isNotEmpty()) return choice
        }

        val numericLine = parseNumericLine(response, candidateCount, maxClips)
        if (numericLine.isNotEmpty()) return numericLine

        val strong = parseStrong(response, candidateCount)
        if (strong.isNotEmpty()) return strong.take(maxClips)
        return emptyList()
    }

    /** Берёт последнюю строку, целиком состоящую из номеров и разделителей. */
    fun parseNumericLine(response: String, candidateCount: Int, maxClips: Int): List<Int> {
        val numericLine = response.lineSequence()
            .map { it.trim().trim('*', '_', ' ') }
            .filter { it.isNotEmpty() }
            .lastOrNull { it.matches(Regex("[\\d\\s,;.:—–-]+")) }
            ?: return emptyList()
        return numbers(numericLine, candidateCount, maxClips)
    }

    /** Понимает «фрагмент 3», «номер 5», если модель не написала чистый список. */
    fun parseMentions(response: String, candidateCount: Int, maxClips: Int): List<Int> {
        return Regex("(?i)(?:фрагмент|номер|вариант|клип)\\s*[№#:]?\\s*(\\d+)")
            .findAll(response)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .filter { it in 1..candidateCount }
            .distinct()
            .take(maxClips)
            .toList()
    }

    /**
     * Мягкий разбор: принимаем ответ, только если он целиком похож на список номеров.
     * Это защищает от случайных чисел в рассуждениях модели.
     */
    fun parseLooseChoice(response: String, candidateCount: Int, maxClips: Int): List<Int> {
        val lower = response.lowercase()
        val answerIndex = listOf("ответ", "выбор", "итог")
            .map { lower.lastIndexOf(it) }
            .maxOrNull() ?: -1
        val raw = if (answerIndex >= 0 && answerIndex + 5 <= response.length) {
            response.substring(answerIndex + 5)
        } else {
            response
        }
        val cleaned = raw.trim().trim('.', ':', ' ', '\n', '\r', '—', '-')
        if (!cleaned.matches(Regex("[\\d,\\s.;:—–-]+"))) return emptyList()
        return numbers(cleaned, candidateCount, maxClips)
    }

    fun parseStrong(response: String, candidateCount: Int): List<Int> =
        parseVerdicts(response, "сильный", candidateCount)

    fun parseWeak(response: String, candidateCount: Int): List<Int> =
        parseVerdicts(response, "слабый", candidateCount)

    private fun parseVerdicts(
        response: String,
        verdict: String,
        candidateCount: Int
    ): List<Int> {
        return Regex(
            "(?im)^\\s*(?:фрагмент\\s*)?(\\d+)\\s*[.)—:-]?[*_\\s]*$verdict"
        ).findAll(response)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .filter { it in 1..candidateCount }
            .distinct()
            .toList()
    }

    private fun numbers(text: String, candidateCount: Int, maxClips: Int): List<Int> {
        return Regex("\\d+")
            .findAll(text)
            .mapNotNull { it.value.toIntOrNull() }
            .filter { it in 1..candidateCount }
            .distinct()
            .take(maxClips)
            .toList()
    }

    private fun candidateList(
        candidates: List<SuggestedClip>,
        hints: Map<Int, String>,
        bodyLimit: Int = 140
    ): String = candidates.mapIndexed { index, clip ->
        val full = clip.text.replace(Regex("\\s+"), " ").trim()
        val body = clipBody(full, bodyLimit)
        val seconds = ((clip.endMs - clip.startMs) / 1000).coerceAtLeast(1)
        val length = if (seconds >= 120) "${seconds / 60} мин" else "$seconds с"
        val hint = hints[index]?.takeIf { it.isNotBlank() } ?: hintOf(clip)
        val prefix = if (hint.isBlank()) "" else " [$hint]"
        "${index + 1}. [$length]$prefix $body"
    }.joinToString("\n")

    private fun clipBody(full: String, limit: Int): String {
        if (full.length <= limit) return full
        val head = (limit * 2 / 5).coerceAtLeast(20)
        val tail = head
        val middle = (limit - head - tail).coerceAtLeast(20)
        val middleStart = (full.length / 2 - middle / 2).coerceAtLeast(0)
        val middleEnd = (middleStart + middle).coerceAtMost(full.length)
        return "${full.take(head)} … ${full.substring(middleStart, middleEnd).trim()} … ${full.takeLast(tail)}"
    }

    private fun hintOf(clip: SuggestedClip): String {
        val parts = mutableListOf<String>()
        clip.visual?.let { visual ->
            parts += "движение ${oneDecimal(visual.score)}"
            if (visual.cuts > 0) parts += "склейки ${visual.cuts}"
        }
        clip.audio?.let { audio ->
            parts += "звук ${oneDecimal(audio.energy)}"
        }
        return parts.joinToString(", ")
    }

    private fun oneDecimal(value: Float): String =
        String.format(Locale.US, "%.1f", value)
}
