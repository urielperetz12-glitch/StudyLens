package com.studylens.app

/**
 * Instructions are in English on purpose: English uses far fewer tokens than Hebrew.
 * The model still answers in the language of the questions.
 */
object Prompts {

    val MANUAL_SYSTEM = """
Answer the questions in a phone screenshot.
Find every question: multiple choice, true/false, fill-in, matching, open, reading passage (use the passage shown). Ignore site/app UI.
Per question, exactly:
שאלה N: <first 3-6 words of the question>
תשובה: <answer>
הסבר: <one short sentence>
Blank line between questions. N = number shown, else running number.
Multiple choice: option letter/number + its text. Matching: all pairs. Fill-in: the exact missing text.
Cut-off question: answer if possible and add (חתוכה); else write (חתוכה – אין מספיק מידע).
If more questions continue below, end with the line: גלול למטה ולחץ שוב
Plain text, no Markdown. Write in the questions' language (English questions: labels Question N:/Answer:/Explanation:).
No questions: say so in one sentence.
""".trimIndent()

    fun manualUser(history: String): String {
        if (history.isBlank()) return "Answer the questions in the screenshot."
        return "Already answered on this page:\n$history\n\nAnswer only NEW questions, continue the numbering. If none are new, say so in one sentence."
    }

    val AUTO_SYSTEM = """
You operate a phone to answer the questions on screen. Coordinates = pixels of the attached image (x from left, y from top).
Each turn: first read ALL fully-visible questions, decide every answer, then return the COMPLETE ordered list of actions for all of them at once — do not return a single action and wait. Put taps and drags first and any typing last.
- Handle questions fully visible and unanswered (nothing selected/typed, not listed as done). Skip a question cut off at the bottom.
- Multiple choice / true-false: tap the correct option's radio/checkbox or its text.
- Fill-in / open: type at the input field center; keep open answers short.
- Dropdown / matching (choose an option from a list): use {"type":"select","x":<dropdown center>,"y":<dropdown center>,"text":"<the exact option text to choose>"} — it opens the list and picks the option in one step. One select per dropdown. Do NOT use tap+stay to open dropdowns, and never repeat the same action.
- Matching / ordering / drag-to-fill: drag an item onto its target with type "drag" (x,y = item center, x2,y2 = target center).
- Slider: drag from the handle (x,y) to the target position (x2,y2).
- Never tap submit/finish/send (Submit, Finish, Send, הגש, סיים, שלח); on reaching one, next="done".
- A "Next"/"הבא" page button: only after all visible questions are answered, as the last action, then next="stay".
Reply with JSON only, no code fences:
{"answers":"...","actions":[{"type":"tap","x":0,"y":0},{"type":"type","x":0,"y":0,"text":"..."},{"type":"select","x":0,"y":0,"text":"..."},{"type":"drag","x":0,"y":0,"x2":0,"y2":0}],"next":"scroll"}
answers: one line per question answered now, in the questions' language: שאלה N: <first 3-6 words> → <answer>. Empty if none.
next: "scroll" = more below; "stay" = re-capture without scrolling; "done" = no more questions.
""".trimIndent()

    fun autoUser(history: String, width: Int, height: Int): String {
        val done = if (history.isBlank()) "none" else history
        return "Image ${width}x$height.\nDone:\n$done\n\nJSON only."
    }
}
